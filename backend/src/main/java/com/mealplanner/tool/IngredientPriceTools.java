package com.mealplanner.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.IngredientPrice;
import com.mealplanner.unit.UnitConverter;
import com.mealplanner.unit.UnitConverter.UnitSpec;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * The ingredient price lookup tool exposed to the model.
 *
 * <p>This is the showcase piece of the project: the LLM does <em>not</em> know any prices.
 * When it needs to cost a dish it has to call {@link #lookupIngredientPrice(String)} and let this
 * class answer. The tool is registered with Spring AI via {@code @Tool}, so the model receives the
 * JSON schema of these methods and decides on its own which ingredients to price and when.
 */
@Component
public class IngredientPriceTools {

	/**
	 * Price database keyed by normalized ingredient name.
	 *
	 * <p>Values are representative Chinese supermarket prices in CNY, deliberately small and
	 * reviewable so the demo output stays believable for a ~100 CNY budget.
	 *
	 * <p>This is an instance field on purpose: the application wires a single tool bean, so every
	 * caller still shares one database, but a test can build its own instance and mutate prices
	 * without leaking them into the next test.
	 */
	private final Map<String, IngredientPrice> priceDb = new ConcurrentHashMap<>();

	/** Where the officially published wholesale prices come from. */
	public static final String OFFICIAL_SOURCE = "农业农村部全国农产品批发价格日报";

	/**
	 * Load the bundled sample prices from {@code data/prices.json}.
	 *
	 * <p>The file is the single source of truth for the sample prices: the backend and the offline
	 * mock service both read it, so a price can never be one thing in the application and another
	 * in the tests.
	 *
	 * <p>Format: an object mapping the ingredient name to its pack unit, price per pack and
	 * shopping category.
	 */
	private void loadSamplePrices() {
		try (InputStream input = IngredientPriceTools.class.getResourceAsStream("/data/prices.json")) {
			if (input == null) {
				throw new IllegalStateException("找不到价格库资源 data/prices.json");
			}
			Map<String, Map<String, Object>> raw = objectMapper.readValue(input, new TypeReference<>() {
			});
			raw.forEach((name, entry) -> put(
					name,
					String.valueOf(entry.get("unit")),
					((Number) entry.get("unitPrice")).doubleValue(),
					String.valueOf(entry.get("category"))));
		}
		catch (IOException ex) {
			throw new IllegalStateException("价格库 data/prices.json 读取失败", ex);
		}
	}

	private void put(String name, String unit, double unitPrice, String category) {
		priceDb.put(normalize(name), new IngredientPrice(true, name, unit, unitPrice, category, List.of()));
	}

	/**
	 * Publish an officially published wholesale price for an ingredient.
	 *
	 * <p>The daily bulletin quotes every product by weight, while the price database sells countable
	 * goods by the piece. Overwriting a countable pack such as {@code 鸡蛋 10个} with a weight would
	 * change the unit family of that ingredient, and every dish asking for "3 个" would then cost
	 * nothing because the amount can no longer be compared with the pack. The official figure is
	 * therefore only written into the pack price when the existing pack is weighed as well; otherwise
	 * the pack price and its unit stay untouched and the official figure is kept as a reference.
	 *
	 * @param name ingredient name in Chinese, e.g. "鸡蛋"
	 * @param yuanPerKg published wholesale price in CNY per kilogram
	 * @param category shopping category the ingredient belongs to
	 * @param priceDate publication date of the bulletin
	 */
	public void publishOfficialPrice(String name, double yuanPerKg, String category,
			java.time.LocalDate priceDate) {
		if (name == null || name.isBlank() || !Double.isFinite(yuanPerKg) || yuanPerKg <= 0) {
			return;
		}
		String key = normalize(name);
		String date = priceDate == null ? null : priceDate.toString();
		IngredientPrice existing = priceDb.get(key);

		if (existing == null) {
			// A product the sample database does not carry: sell it in the usual 500 g pack.
			priceDb.put(key, new IngredientPrice(true, name, "500g", round(yuanPerKg / 2.0), category,
					List.of(), OFFICIAL_SOURCE, date, round(yuanPerKg), date));
			return;
		}

		UnitSpec pack = UnitConverter.parse(existing.unit());
		if (pack.isWeight() && pack.baseSize() > 0) {
			// The pack is weighed, so a price per kilogram can be expressed in it exactly.
			double perPack = yuanPerKg * pack.baseSize() / 1000.0;
			priceDb.put(key, new IngredientPrice(true, existing.name(), existing.unit(), round(perPack),
					existing.category(), List.of(), OFFICIAL_SOURCE, date, round(yuanPerKg), date));
		}
		else {
			// The pack is counted or measured by volume. Keep it exactly as it is and only remember
			// the official figure, so no amount of that ingredient ever becomes unpriceable.
			priceDb.put(key, new IngredientPrice(true, existing.name(), existing.unit(), existing.unitPrice(),
					existing.category(), List.of(), existing.source(), existing.priceDate(),
					round(yuanPerKg), date));
		}
	}

	private final ObjectMapper objectMapper;

	public IngredientPriceTools(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
		loadSamplePrices();
	}

	/**
	 * Look up the current price of a single ingredient.
	 *
	 * <p>Called by the model through Spring AI function calling. The return value is serialized
	 * to JSON and fed back into the conversation, so the model can reason about cost.
	 *
	 * @param name ingredient name in Chinese, e.g. "鸡胸肉"
	 * @return JSON payload with the unit price, unit and shopping category
	 */
	@Tool(name = "lookupIngredientPrice",
			description = """
					查询单个食材的当前单价（单位：人民币元）。当需要为菜品估算成本、判断是否符合预算时调用。
					参数 name 使用中文食材名。返回包含 unit（计价单位）、unitPrice（单价）、category（购物分类）。
					若找不到完全匹配的食材，会返回 found=false 以及若干相近食材的建议价格。""")
	public String lookupIngredientPrice(
			@ToolParam(description = "食材名称，使用中文，例如「鸡胸肉」「番茄」「鸡蛋」", required = true) String name) {
		IngredientPrice price = priceDb.get(normalize(name));

		if (price == null) {
			List<IngredientPrice> alternatives = findSimilar(name);
			IngredientPrice miss = IngredientPrice.notFound(name, alternatives);
			return toJson(miss);
		}
		return toJson(price);
	}

	/**
	 * Look up the prices of several ingredients in one call.
	 *
	 * <p>Batching keeps the number of round trips low when the model prices a whole dish.
	 *
	 * @param names ingredient names in Chinese
	 * @return JSON payload with one entry per ingredient
	 */
	@Tool(name = "lookupIngredientPrices",
			description = """
					批量查询多个食材的单价（单位：人民币元），用于一次性为一道菜或一天的菜单估算成本。
					参数 names 是中文食材名数组。返回数组，每项含 name、unit、unitPrice、category、found。""")
	public String lookupIngredientPrices(
			@ToolParam(description = "食材名称数组，使用中文，例如 [\"鸡胸肉\", \"番茄\"]", required = true) List<String> names) {
		List<IngredientPrice> results = new ArrayList<>();
		for (String name : names == null ? List.<String>of() : names) {
			IngredientPrice price = priceDb.get(normalize(name));
			results.add(price != null ? price : IngredientPrice.notFound(name, findSimilar(name)));
		}
		return toJson(results);
	}

	/**
	 * Estimate the cost of a whole dish from its ingredient list.
	 *
	 * @param ingredients comma separated "name:quantity:unit" triples, e.g. "鸡胸肉:300:g"
	 * @return JSON payload with the per-ingredient breakdown and the total
	 */
	@Tool(name = "estimateDishCost",
			description = """
					根据食材清单估算一道菜的总成本（单位：人民币元），并给出每种食材的成本占比。
					ingredients 形如 "鸡胸肉:300:g" 的逗号分隔字符串，格式为 名称:数量:单位。
					返回 total（总成本）与 items 明细。""")
	public String estimateDishCost(
			@ToolParam(description = "食材清单，形如 \"鸡胸肉:300:g,番茄:200:g\"，名称:数量:单位", required = true) String ingredients) {
		List<Map<String, Object>> items = new ArrayList<>();
		double total = 0.0;

		if (ingredients != null && !ingredients.isBlank()) {
			for (String part : ingredients.split(",")) {
				String[] parts = part.trim().split(":");
				if (parts.length < 2) {
					continue;
				}
				String name = parts[0].trim();
				double quantity = parseQuantity(parts[1]);
				String unit = parts.length > 2 ? parts[2].trim() : "";

				IngredientPrice price = priceDb.get(normalize(name));
				double cost = price != null ? costFromPrice(price, quantity, unit) : 0.0;
				total += cost;

				Map<String, Object> item = new LinkedHashMap<>();
				item.put("name", name);
				item.put("quantity", quantity);
				item.put("unit", unit);
				item.put("estimatedCost", round(cost));
				item.put("found", price != null);
				items.add(item);
			}
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("total", round(total));
		result.put("currency", "CNY");
		result.put("items", items);
		return toJson(result);
	}

	/**
	 * The entries whose prices came from the official bulletin, or that carry an official
	 * reference price.
	 *
	 * <p>These are the only entries worth persisting: everything else is a bundled sample price
	 * that lives in source control.
	 *
	 * @return the entries, ordered by name
	 */
	public List<IngredientPrice> officialEntries() {
		return priceDb.values().stream()
				.filter(price -> price.officialPricePerKg() != null || OFFICIAL_SOURCE.equals(price.source()))
				.sorted(java.util.Comparator.comparing(IngredientPrice::name))
				.toList();
	}

	/**
	 * Restore entries from a price snapshot.
	 *
	 * <p>The entries were validated against the unit families when they were written, so they are
	 * trusted here - re-validating against the bundled sample would reject the ingredients the
	 * bulletin adds that the sample database does not carry.
	 *
	 * @param entries the snapshot entries
	 */
	public void restoreSnapshot(List<IngredientPrice> entries) {
		if (entries == null) {
			return;
		}
		for (IngredientPrice entry : entries) {
			if (entry == null || !entry.found() || entry.name() == null || entry.name().isBlank()) {
				continue;
			}
			priceDb.put(normalize(entry.name()), entry);
		}
	}

	/**
	 * All ingredient names known to the price database.
	 *
	 * <p>Not a model-facing tool; used by the backend to price the shopping list and to populate
	 * the ingredient picker in the UI.
	 */
	public List<String> knownIngredientNames() {
		return priceDb.values().stream().map(IngredientPrice::name).distinct().sorted().toList();
	}

	/**
	 * Find ingredients whose name is close to the requested one.
	 *
	 * <p>Scores candidates by shared characters so that a miss on "鸡翅" still surfaces "鸡腿" and
	 * "鸡胸肉" instead of leaving the model with nothing.
	 */
	private List<IngredientPrice> findSimilar(String name) {
		if (name == null || name.isBlank()) {
			return List.of();
		}
		String target = normalize(name);

		List<Scored> scored = new ArrayList<>();
		for (IngredientPrice candidate : priceDb.values()) {
			int score = similarity(target, normalize(candidate.name()));
			if (score > 0) {
				scored.add(new Scored(candidate, score));
			}
		}
		scored.sort((a, b) -> Integer.compare(b.score(), a.score()));
		return scored.stream().limit(3).map(Scored::price).toList();
	}

	/** A price entry paired with its similarity score, used only for ranking alternatives. */
	private record Scored(IngredientPrice price, int score) {
	}

	/**
	 * Simple character-overlap score between two ingredient names.
	 *
	 * @return 0 when the names share nothing, otherwise a positive score
	 */
	private int similarity(String a, String b) {
		if (a.isEmpty() || b.isEmpty()) {
			return 0;
		}
		if (a.equals(b)) {
			return 100;
		}
		if (a.contains(b) || b.contains(a)) {
			return 80;
		}

		int shared = 0;
		for (char ch : a.toCharArray()) {
			if (b.indexOf(ch) >= 0) {
				shared++;
			}
		}
		return shared;
	}

	/** Normalize so that "西红柿" and "番茄", or stray whitespace, still match. */
	private static String normalize(String name) {
		if (name == null) {
			return "";
		}
		return name.trim().toLowerCase(Locale.ROOT).replace(" ", "").replace("（", "(").replace("）", ")");
	}

	/**
	 * Reads the base quantity out of a price entry such as {@code "500g"}.
	 *
	 * <p>The price database stores the pack size together with the unit, so the number has to be
	 * split off before any unit conversion can happen.
	 *
	 * @return the pack size, or 0 when unparseable
	 */
	public static double parsePriceQuantity(String priceUnit) {
		UnitSpec spec = UnitConverter.parse(priceUnit);
		return spec.composite() ? spec.compositeSize() : 0.0;
	}

	/**
	 * Reads the unit out of a price entry such as {@code "500g"}.
	 */
	public static String parsePriceUnitName(String priceUnit) {
		UnitSpec spec = UnitConverter.parse(priceUnit);
		return spec.isKnown() ? spec.baseUnit() : "";
	}

	/**
	 * Convert an amount into a comparable base unit (grams for weight, millilitres for volume,
	 * items for countable ingredients).
	 *
	 * <p>Public so the shopping list pricing in {@code IngredientPriceService} uses exactly the
	 * same conversion rules as the tool exposed to the model.
	 *
	 * <p>Composite units such as {@code "500g"} are read as a multiple of that pack, which is the
	 * convention the price tool itself uses and therefore the convention the model copies into its
	 * answer: {@code 1.0} of {@code "500g"} is one pack of 500 g.
	 */
	public static double toBaseUnits(double quantity, String unit) {
		return UnitConverter.toBaseUnits(quantity, unit);
	}

	/**
	 * Cost of buying {@code quantity} of {@code unit}, given a price entry, in CNY.
	 *
	 * <p>Shared by the tool and the shopping list service so both sides always agree. Amounts that
	 * cannot be compared with the pack - a piece of tomato against a pack measured in grams, for
	 * instance - cost nothing instead of producing a plausible looking but wrong number.
	 */
	public static double costFromPrice(IngredientPrice price, double quantity, String unit) {
		UnitSpec requested = UnitConverter.parse(unit);
		UnitSpec pack = UnitConverter.parse(price.unit());
		if (!requested.isKnown() || !UnitConverter.sameFamily(requested, pack)) {
			return 0.0;
		}
		double base = toBaseUnits(quantity, unit);
		double packSize = pack.baseSize();
		if (packSize <= 0) {
			return 0.0;
		}
		return round(base / packSize * price.unitPrice());
	}

	/**
	 * Look up an ingredient without going through the JSON round trip.
	 *
	 * <p>Used by the server side pricing code, which needs the price many times per request.
	 *
	 * @return the price entry, or {@code null} when the ingredient is unknown
	 */
	public IngredientPrice lookup(String name) {
		return priceDb.get(normalize(name));
	}

	/** Parse a numeric string, returning 0 when it is not a number. */
	private static double parseQuantity(String raw) {
		try {
			return Double.parseDouble(raw.trim());
		}
		catch (NumberFormatException ex) {
			return 0.0;
		}
	}

	/** Round to two decimals, the precision used for every price in the app. */
	private static double round(double value) {
		return Math.round(value * 100.0) / 100.0;
	}

	private String toJson(Object value) {
		try {
			return objectMapper.writeValueAsString(value);
		}
		catch (Exception ex) {
			return "{\"error\":\"failed to serialize price result\"}";
		}
	}
}
