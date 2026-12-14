package com.mealplanner.service;

import com.mealplanner.model.DayPlan;
import com.mealplanner.model.MealPlan;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.PlanResponse;
import com.mealplanner.model.Recipe;
import com.mealplanner.model.RecipeTemplate;
import com.mealplanner.model.ShoppingItem;
import com.mealplanner.model.SwapRequest;
import java.util.Comparator;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.mealplanner.tool.ToolCallRecordingAdvisor;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClient.CallResponseSpec;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

/**
 * Turns a {@link PlanRequest} into a fully priced meal plan.
 *
 * <p>The flow is the showcase of the backend:
 *
 * <ol>
 * <li>The model receives the user's constraints in a system prompt.</li>
 * <li>It decides it needs prices and <em>itself</em> calls {@code lookupIngredientPrice} /
 * {@code lookupIngredientPrices} / {@code estimateDishCost}. Spring AI executes the Java methods
 * and feeds the results back into the conversation.</li>
 * <li>The final answer is converted into a {@link MealPlan} with a tolerant JSON parser that
 * accepts a reasoning model's preamble or Markdown fence, and the whole exchange is retried
 * a few times when the model returns empty content.</li>
 * </ol>
 */
@Service
public class MealPlanService {

	private static final Logger log = LoggerFactory.getLogger(MealPlanService.class);
	private static final int MAX_ATTEMPTS = 3;

	private final ChatClient chatClient;
	private final ChatClient plainChatClient;
	private final ShoppingListService shoppingListService;
	private final QuantityNormalizer quantityNormalizer;
	private final RecipeLibrary recipeLibrary;
	private final RecipeBinder recipeBinder;
	private final MenuPlanner menuPlanner;
	private final BeanOutputConverter<MealPlan> outputConverter = new BeanOutputConverter<>(MealPlan.class);

	public MealPlanService(@Qualifier("chatClient") ChatClient chatClient,
			@Qualifier("plainChatClient") ChatClient plainChatClient,
			ShoppingListService shoppingListService,
			QuantityNormalizer quantityNormalizer,
			RecipeLibrary recipeLibrary,
			RecipeBinder recipeBinder,
			MenuPlanner menuPlanner) {
		this.chatClient = chatClient;
		this.plainChatClient = plainChatClient;
		this.shoppingListService = shoppingListService;
		this.quantityNormalizer = quantityNormalizer;
		this.recipeLibrary = recipeLibrary;
		this.recipeBinder = recipeBinder;
		this.menuPlanner = menuPlanner;
	}

	public PlanResponse plan(PlanRequest request) {
		EmptyModelResponseException lastFailure = null;
		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			try {
				return callModel(request, attempt);
			}
			catch (EmptyModelResponseException ex) {
				lastFailure = ex;
				if (attempt < MAX_ATTEMPTS) {
					log.warn("Model response unusable (attempt {}/{}) : {}. Retrying with stricter JSON-only instructions.",
							attempt, MAX_ATTEMPTS, ex.getMessage());
				}
			}
		}
		throw lastFailure;
	}

	private PlanResponse callModel(PlanRequest request, int attempt) {
		// Tool callbacks are registered once on the ChatClient bean, so the model can call
		// them without repeating the wiring here.
		ToolCallRecordingAdvisor.reset();

		// The dishes of this plan. The backend picks them because it is the only place that knows
		// what they cost: the model may not invent dishes any more, so the budget has to be
		// respected here.
		List<RecipeTemplate> eligible = recipeLibrary.eligible(request);
		MenuPlanner.Menu menu = menuPlanner.select(request, eligible);
		List<RecipeTemplate> chosen = menu.dishes();
		if (chosen.size() < request.daysOrDefault() * request.mealsPerDayOrDefault()) {
			throw invalid("符合条件的菜品不足，请减少天数、每日菜数或调整偏好");
		}
		if ("pack".equals(request.budgetBasis()) || !request.pantry().isEmpty()) {
			chosen = selectForPurchase(request, eligible, chosen);
		}

		String user = userPrompt(request);
		if (attempt > 1) {
			user += "\n\n重要：上一步没有拿到合法 JSON。这次严格只输出一个 JSON 对象，"
					+ "第一个字符必须是 {，最后一个字符必须是 }，不要输出任何解释文字、Markdown 或思考过程。";
		}
		// Keep the generated JSON schema in the system prompt, but read the raw text ourselves
		// so reasoning models that prepend a sentence can still be parsed.
		CallResponseSpec spec = chatClient.prompt()
				.system(systemPrompt(request, chosen) + "\n\n" + outputConverter.getFormat())
				.user(user)
				.call();

		// content() actually triggers the advisor chain, so read it before collecting tool calls.
		String raw = spec.content();
		List<PlanResponse.ToolInvocation> invocations = extractToolCalls();
		MealPlan plan;
		try {
			plan = parsePlan(raw);
		}
		catch (EmptyModelResponseException ex) {
			if (invocations.isEmpty()) {
				throw ex;
			}
			log.warn("Model produced no JSON after tool calls; asking once more without tools using the collected prices: {}",
					ex.getMessage());
			String enrichedUser = user + "\n\n已查到的真实价格：\n" + formatInvocations(invocations)
					+ "\n\n严禁再调用任何工具。直接输出完整菜单 JSON。";
			String fallback = plainChatClient.prompt()
					.system(systemPrompt(request, chosen) + "\n\n" + outputConverter.getFormat())
					.user(enrichedUser)
					.call()
					.content();
			plan = parsePlan(fallback);
		}
		if (plan.days() == null || plan.days().isEmpty()) {
			throw new EmptyModelResponseException("模型返回的菜单为空");
		}

		// Pull the plan back onto the dishes the backend chose: anything the model made up, or
		// that repeats one already used, is swapped for a chosen dish, and every dish gets the
		// authored amounts.
		// Limit model output to the requested slots. Missing days are filled by complete().
		List<DayPlan> slots = new ArrayList<>();
		for (int i = 0; i < request.daysOrDefault(); i++) {
			var day = i < plan.days().size() ? plan.days().get(i) : null;
			var meals = day == null || day.meals() == null ? List.<Recipe>of()
					: day.meals().stream().limit(request.mealsPerDayOrDefault()).toList();
			slots.add(new DayPlan(i + 1, day == null ? "第 " + (i + 1) + " 天" : day.label(), meals, 0));
		}
		var ordered = new MealPlan(slots, 0, 0, plan.summary(), plan.tips(), List.of());
		MealPlan bound = recipeBinder.bind(ordered, chosen, request.servingsOrDefault());
		bound = recipeBinder.complete(bound, chosen, request.mealsPerDayOrDefault(), request.servingsOrDefault());

		// The model writes quantities in whatever convention it feels like; normalise them before
		// anything is merged or priced, so every later number is built on a real amount.
		MealPlan normalized = quantityNormalizer.normalize(bound);
		return price(request, normalized, invocations);
	}

	private PlanResponse price(PlanRequest request, MealPlan normalized, List<PlanResponse.ToolInvocation> invocations) {
		var shopping = shoppingListService.buildDetailed(normalized, request.pantry());
		double shoppingCost = shopping.exactCost();
		double packCost = shopping.packCost();

		int unknownCount = (int) shopping.items().stream().filter(item -> !item.priceKnown()).count();
		MealPlan enriched = new MealPlan(
				normalized.days(),
				Math.round(normalized.days().stream().mapToDouble(DayPlan::estimatedCost).sum() * 100) / 100.0,
				shoppingCost,
				stripCostFigures(normalized.summary()),
				tipsWithCostLine(normalized.tips(), shoppingCost, packCost, unknownCount),
				invocations.stream().map(PlanResponse.ToolInvocation::tool).distinct().toList());

		return new PlanResponse(enriched, shopping.items(), invocations, request, packCost,
				priceSourceSummary(shopping.items()),
				new PlanResponse.CostSummary(shoppingCost, packCost, unknownCount, unknownCount == 0, request.budgetBasis()));
	}

	private static ResponseStatusException invalid(String message) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
	}

	// Compare the entire basket so shared packs and stocked ingredients are counted only once.
	private double purchaseCost(PlanRequest request, List<RecipeTemplate> dishes) {
		var recipes = dishes.stream().map(RecipeTemplate::toRecipe).toList();
		var day = new DayPlan(1, "", recipes, 0);
		var basket = shoppingListService.buildDetailed(
				new MealPlan(List.of(day), 0, 0, "", List.of(), List.of()), request.pantry());
		if (basket.items().stream().anyMatch(item -> !item.priceKnown())) return Double.POSITIVE_INFINITY;
		return "pack".equals(request.budgetBasis()) ? basket.packCost() : basket.exactCost();
	}

	private List<RecipeTemplate> selectForPurchase(PlanRequest request, List<RecipeTemplate> eligible,
			List<RecipeTemplate> original) {
		var baseline = original.stream().map(d -> recipeLibrary.findByName(d.name())
				.scaledTo(request.servingsOrDefault())).toList();
		double initial = purchaseCost(request, baseline);
		if (initial <= request.budget()) return baseline;

		// Greedy fallback: add the dish with the lowest incremental purchase cost.
		var pool = new ArrayList<>(eligible.stream().map(d -> d.scaledTo(request.servingsOrDefault())).toList());
		var chosen = new ArrayList<RecipeTemplate>();
		while (chosen.size() < baseline.size()) {
			var next = cheapestAddition(request, chosen, pool);
			chosen.add(next);
			pool.remove(next);
		}
		return purchaseCost(request, chosen) < initial ? chosen : baseline;
	}

	private RecipeTemplate cheapestAddition(PlanRequest request, List<RecipeTemplate> fixed,
			List<RecipeTemplate> candidates) {
		return candidates.stream().min(Comparator.comparingDouble(candidate -> {
			var trial = new ArrayList<>(fixed);
			trial.add(candidate);
			return purchaseCost(request, trial);
		})).orElseThrow(() -> invalid("没有其他符合条件的菜，已保留原菜单"));
	}

	public PlanResponse swap(SwapRequest swap) {
		var request = swap.request();
		int perDay = request.mealsPerDayOrDefault();
		if (swap.dishes().size() != request.daysOrDefault() * perDay || swap.index() >= swap.dishes().size()) {
			throw invalid("菜单长度或换菜位置不正确");
		}
		var pool = new ArrayList<>(recipeLibrary.eligible(request).stream()
				.map(d -> d.scaledTo(request.servingsOrDefault())).toList());
		var dishes = new ArrayList<RecipeTemplate>();
		for (String name : swap.dishes()) {
			var dish = pool.stream().filter(d -> d.name().equals(name)).findFirst()
					.orElseThrow(() -> invalid("菜单包含重复或不符合条件的菜品"));
			dishes.add(dish);
			pool.remove(dish);
		}
		dishes.remove(swap.index().intValue());
		dishes.add(swap.index(), cheapestAddition(request, dishes, pool));
		var days = new ArrayList<DayPlan>();
		for (int i = 0; i < request.daysOrDefault(); i++) {
			var meals = dishes.subList(i * perDay, (i + 1) * perDay).stream().map(RecipeTemplate::toRecipe).toList();
			days.add(new DayPlan(i + 1, "第 " + (i + 1) + " 天", meals, recipeBinder.dayCost(meals)));
		}
		var plan = new MealPlan(days, 0, 0, "已换菜 · " + dishes.size() + " 道菜", List.of(), List.of());
		return price(request, quantityNormalizer.normalize(plan), List.of());
	}

	/**
	 * Counts how many shopping list lines were priced from the official bulletin.
	 *
	 * <p>Only the lines whose pack price actually comes from the bulletin count as official: an
	 * ingredient the bulletin mentions but whose pack cannot be expressed in CNY per kilogram - eggs
	 * are sold by the piece - keeps its sample price.
	 */
	private static PlanResponse.PriceSourceSummary priceSourceSummary(List<ShoppingItem> items) {
		int official = 0;
		int unknown = 0;
		String latest = null;
		for (ShoppingItem item : items) {
			if (!item.priceKnown()) {
				unknown++;
				continue;
			}
			if (ShoppingItem.SOURCE_OFFICIAL.equals(item.priceSource())) {
				official++;
				if (item.priceDate() != null && (latest == null || item.priceDate().compareTo(latest) > 0)) {
					latest = item.priceDate();
				}
			}
		}
		return new PlanResponse.PriceSourceSummary(official, items.size() - official - unknown, unknown, latest);
	}

	/** Signals an empty/unparseable model reply that is worth one retry. */
	private static class EmptyModelResponseException extends RuntimeException {
		EmptyModelResponseException(String message) {
			super(message);
		}

		EmptyModelResponseException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private MealPlan parsePlan(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new EmptyModelResponseException("模型返回了空内容");
		}
		String text = stripCodeFence(raw.trim());
		try {
			MealPlan direct = outputConverter.convert(text);
			if (direct != null && direct.days() != null && !direct.days().isEmpty()) {
				return direct;
			}
		}
		catch (Exception ignored) {
			// Fall through to the tolerant extractor below.
		}
		String json = extractFirstJsonObject(text);
		if (json == null) {
			throw new EmptyModelResponseException("模型没有返回 JSON: " + preview(text));
		}
		try {
			return outputConverter.convert(json);
		}
		catch (Exception ex) {
			throw new EmptyModelResponseException("模型返回的 JSON 无法解析: " + ex.getMessage(), ex);
		}
	}

	private static String stripCodeFence(String text) {
		if (!text.startsWith("```")) {
			return text;
		}
		int firstNewline = text.indexOf('\n');
		String body = firstNewline < 0 ? "" : text.substring(firstNewline + 1);
		int closing = body.lastIndexOf("```");
		if (closing >= 0) {
			body = body.substring(0, closing);
		}
		return body.trim();
	}

	/** Extracts the first balanced JSON object, tolerating prose before or after it. */
	static String extractFirstJsonObject(String text) {
		int start = text.indexOf('{');
		if (start < 0) {
			return null;
		}
		int depth = 0;
		boolean inString = false;
		boolean escaped = false;
		for (int i = start; i < text.length(); i++) {
			char c = text.charAt(i);
			if (inString) {
				if (escaped) {
					escaped = false;
				}
				else if (c == '\\') {
					escaped = true;
				}
				else if (c == '"') {
					inString = false;
				}
				continue;
			}
			if (c == '"') {
				inString = true;
			}
			else if (c == '{') {
				depth++;
			}
			else if (c == '}') {
				depth--;
				if (depth == 0) {
					return text.substring(start, i + 1);
				}
			}
		}
		return null;
	}

	private static String preview(String text) {
		return text.length() <= 120 ? text : text.substring(0, 120) + "...";
	}

	/**
	 * Matches the money the model wrote down: either a currency symbol in front of a number
	 * ({@code ¥59.14}) or a number followed by {@code 元}.
	 */
	private static final Pattern COST_FIGURE = Pattern.compile("[¥￥]\\s*\\d+(?:\\.\\d+)?\\s*元?|\\d+(?:\\.\\d+)?\\s*元");

	/**
	 * Removes every amount the model wrote from its own prose.
	 *
	 * <p>The model never sees the merged shopping list, so any figure it writes down is a guess.
	 * Rewriting those guesses was tempting - replace them with the number computed here - but the
	 * text around them decides what the number means: "整���约需 493 元" is a pack cost while
	 * "红烧肉成本约 15 元" is a single dish, and a regex cannot tell them apart. Replacing every
	 * figure with the total silently turned per-dish costs into totals.
	 *
	 * <p>So the figures are taken out and the money is rendered from the structured fields
	 * instead: {@code plan.estimatedShoppingCost} and {@code shoppingPackCost}. The prose keeps
	 * saying what the menu is about; the numbers come from the arithmetic.
	 *
	 * @param text the model's own text
	 * @return the text without any amount in it
	 */
	static String stripCostFigures(String text) {
		if (text == null || text.isBlank()) {
			return text;
		}
		String stripped = COST_FIGURE.matcher(text).replaceAll(" ");
		return tidy(stripped);
	}

	/**
	 * Cleans up the punctuation that is left behind once the amounts are gone.
	 *
	 * @param text the text without amounts
	 * @return readable text
	 */
	private static String tidy(String text) {
		String result = text;
		// Empty brackets and the words that introduced the amount.
		result = result.replaceAll("[（(]\\s*[）)]", "");
		result = result.replaceAll("\\s*[，,、]\\s*(?=[。！？；，、\\s]|$)", "");
		result = result.replaceAll("(?<=[。！？；])\\s*,", "");
		result = result.replaceAll("\\s{2,}", " ");
		result = result.replaceAll("^\\s*[，,、。\\s]+", "");
		result = result.replaceAll("[，,、]\\s*$", "");
		// A clause like "实测采购成本 ¥93.57" becomes a dangling "实测采购成本" once the amount
		// is gone. Drop the lead-in too; the authoritative cost line lives in the tips.
		result = result.replaceAll("[，,、]?\\s*(?:实测|估算|预计)?(?:采购)?成本\\s*$", "");
		result = result.replaceAll("^\\s*(?:实测|估算|预计)?(?:采购)?成本\\s*[，,、]\\s*", "");
		return result.trim();
	}

	/**
	 * Strips the amounts from the tips and appends the authoritative cost breakdown.
	 *
	 * <p>The last line is written by the backend, so it is the one place where a cost figure is
	 * guaranteed to be right. When some lines have no price the line says so explicitly: the sum
	 * only covers the priced lines, and presenting it as the plan's cost would overstate how
	 * complete the budget conclusion is.
	 */
	static List<String> tipsWithCostLine(List<String> tips, double exactCost, double packCost, int unknownCount) {
		List<String> result = new ArrayList<>();
		if (tips != null) {
			for (String tip : tips) {
				String cleaned = stripCostFigures(tip);
				if (cleaned != null && !cleaned.isBlank()) {
					result.add(cleaned);
				}
			}
		}
		if (unknownCount > 0) {
			result.add(String.format(java.util.Locale.ROOT,
					"本次采购：已知成本按实际用量约需 ¥%.2f，按超市整包购买约需 ¥%.2f；另有 %d 项食材缺价，合计未包含，预算结论不完整。",
					exactCost, packCost, unknownCount));
		}
		else {
			result.add(String.format(java.util.Locale.ROOT,
					"本次采购：按实际用量约需 ¥%.2f，按超市整包购买约需 ¥%.2f。",
					exactCost, packCost));
		}
		return result;
	}

	private static String formatInvocations(List<PlanResponse.ToolInvocation> invocations) {
		StringBuilder sb = new StringBuilder();
		for (PlanResponse.ToolInvocation invocation : invocations) {
			sb.append("- ").append(invocation.tool()).append('(').append(invocation.arguments()).append(") -> ")
					.append(invocation.result() == null ? "" : invocation.result()).append('\n');
		}
		return sb.toString();
	}

	/**
	 * Reads the tool calls the model made during the exchange.
	 *
	 * <p>These are recorded by {@link ToolCallRecordingAdvisor}, which sits in front of the
	 * function-calling advisor; the final chat response only carries the last turn, so the
	 * intermediate calls have to be captured separately.
	 */
	private List<PlanResponse.ToolInvocation> extractToolCalls() {
		return ToolCallRecordingAdvisor.invocations().stream()
				.map(invocation -> new PlanResponse.ToolInvocation(
						invocation.tool(),
						invocation.arguments(),
						invocation.result() == null ? "" : invocation.result()))
				.toList();
	}

	private String systemPrompt(PlanRequest request, List<RecipeTemplate> pool) {
		StringBuilder sb = new StringBuilder();
		sb.append("""
				你是一位专业的家庭菜谱规划师。你的任务是根据用户的预算、天数和口味限制，规划出可执行的家庭菜单。

				工作流程（必须遵守）：
				1. 先为每道菜选出所需食材。
				2. 在给出菜品之前，调用查询价格工具获取真实单价，再据此估算成本。不要凭空编造价格。
				3. 如果某道菜的预估成本明显超出预算，应主动调整菜品或份量，并说明原因。
				4. 最后一次性输出完整的菜单 JSON。

				硬性要求：
				- 你只能调用 lookupIngredientPrices 这一个工具，并且最多调用一次；拿到价格后必须立即输出最终 JSON。
				- 严格输出 JSON，不要输出 Markdown 代码块标记或任何解释性文字。
				- estimatedTotalCost 为各道菜成本之和；estimatedShoppingCost 为合并同类食材后的实际采购成本。
				- spicyLevel 在用户要求不吃辣时必须为 "none"。
				""");
		if (request.avoidSpicyOrDefault()) {
			sb.append("- 用户要求不吃辣：所有菜品不得使用辣椒、花椒、辣酱等辣味调料，spicyLevel 一律填 \"none\"。\n");
		}
		sb.append("""
				- 每道菜需要 3-6 个食材，步骤写成 3-6 步，每步一句话。
				- 食材名称使用中文。
				- summary 用一句话概括整体菜单；tips 给出 2-4 条实用建议。
				""");
		sb.append("""
				金额（重要）：
				- summary 与 tips 里不要写任何金额，不要出现 ¥、￥ 或「元」。金额由后端统一计算并展示，
				  你写出来的数字一定是错的。
				- 也不要写预算数字，只描述菜单本身（口味、荤素搭配、烹饪时间）。
				""");
		sb.append("""
				食材用量（必须严格遵守，直接影响采购金额计算）：
				- quantity 是这道菜实际用量的绝对数值，unit 只能是基础单位：重量用 g（克），体积用 ml（毫升），计数用 个/根/枚/片/张/块。
				- 严禁把 unit 写成价格工具返回的包装规格（例如 500g、10个、1L），也严禁用千克数值配克单位（例如 quantity=1.25, unit="g" 是错的，应写 1250 g）。
				- 调料直接写克或毫升（例如 盐 3、生抽 15、食用油 20），不要写 0.003 这种千克数值。
				- description 只描述这道菜本身（例如"金黄酥软、咸香下饭"），不要写成调味说明或操作步骤。
				""");
		if (pool != null && !pool.isEmpty()) {
			sb.append("本次菜单（已经替你选好并算过预算，只允许使用下面这几道菜，不要自创菜名，也不要重复）：\n");
			sb.append(recipeLibrary.digest(pool));
			sb.append("\n");
			sb.append("写菜单的要求：\n");
			sb.append("- 把上面这几道菜全部用上，每道菜只出现一次，并安排到这 ")
					.append(request.daysOrDefault()).append(" 天里，每天 ")
					.append(request.mealsPerDayOrDefault()).append(" 道。\n");
			sb.append("- 食材与用量直接照抄清单里给出的数值，不要改动。\n");
			sb.append("- 步骤可以结合清单里的食材自己写得更贴合，但不要改动食材种类。\n");
			sb.append("- description 写这道菜本身的卖点（一句话），不要写成调味说明或操作步骤。\n");
		}
		return sb.toString();
	}

	private String userPrompt(PlanRequest request) {
		StringBuilder sb = new StringBuilder();
		sb.append("请为我规划 ").append(request.daysOrDefault()).append(" 天的家庭菜单。\n");
		sb.append("- 预算：").append(request.budget()).append(" 元（这是全部 ").append(request.daysOrDefault())
				.append(" 天的食材采购总预算，请严格控制）\n");
		sb.append("- 每天 ").append(request.mealsPerDayOrDefault()).append(" 道菜\n");
		sb.append("- 用餐人数：").append(request.servingsOrDefault()).append(" 人\n");
		sb.append("- 忌口：").append(request.avoidSpicyOrDefault() ? "不吃辣" : "无限制").append("\n");
		String staple = request.staplePreference() == null ? "ANY" : request.staplePreference();
		switch (staple) {
			case "RICE" -> sb.append("- 主食偏好：米饭类主食为主（米饭、炒饭、粥等），不要安排面食类主食。\n");
			case "NOODLES" -> sb.append("- 主食偏好：面食类主食为主（面条、馒头、饺子、包子等），不要安排米饭类主食。\n");
			default -> sb.append("- 主食偏好：不限，主食可在米饭类与面食类之间搭配。\n");
		}

		List<String> preferences = request.preferencesOrEmpty();
		if (!preferences.isEmpty()) {
			sb.append("- 口味偏好：").append(String.join("、", preferences)).append("\n");
		}
		List<String> excluded = request.excludedOrEmpty();
		if (!excluded.isEmpty()) {
			sb.append("- 绝对不能用的食材：").append(String.join("、", excluded)).append("\n");
		}
		sb.append("\n请先查询价格再给出菜单。");
		return sb.toString();
	}
}
