package com.mealplanner.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.RecipeTemplate;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The curated dish library.
 *
 * <p>Without it every menu is whatever the model happens to invent, which is why dishes used to
 * repeat across the days of a plan. With it the backend can offer a concrete set of dishes that
 * respects the user's constraints, and it can tell afterwards whether the model stayed inside that
 * set.
 *
 * <p>The library lives in {@code data/recipes.json} so it can be extended without touching code.
 * The offline mock service reads the same file, so the tests exercise the dishes the application
 * actually serves.
 */
@Component
public class RecipeLibrary {

	/** Resource path of the library file inside the backend jar. */
	public static final String RESOURCE = "/data/recipes.json";

	/** Ingredient aliases, so "西红柿" and "番茄" count as the same thing. */
	public static final String ALIAS_RESOURCE = "/data/ingredient-aliases.json";

	/** Dietary rules: which ingredients are spicy, which belong to an allergen group. */
	public static final String RULES_RESOURCE = "/data/dietary-rules.json";

	private final List<RecipeTemplate> recipes;

	private final Map<String, RecipeTemplate> byName;

	private final Map<String, Set<String>> aliasIndex;

	private final Map<String, List<String>> allergenRules;

	private final Set<String> spicyIngredients;

	public RecipeLibrary(ObjectMapper objectMapper) {
		this.aliasIndex = loadAliases(objectMapper);
		DietaryRules rules = loadRules(objectMapper);
		this.allergenRules = rules.allergens();
		this.spicyIngredients = rules.spicyIngredients();
		List<RecipeTemplate> loaded = load(objectMapper);
		// The library file carries no allergen data; derive it from the ingredient rules so the
		// field is always populated without hand-editing every dish.
		this.recipes = loaded.stream()
				.map(recipe -> recipe.allergens().isEmpty() ? withAllergens(recipe, allergensOf(recipe)) : recipe)
				.toList();
		Map<String, RecipeTemplate> index = new LinkedHashMap<>();
		for (RecipeTemplate recipe : recipes) {
			index.put(key(recipe.name()), recipe);
		}
		this.byName = Collections.unmodifiableMap(index);
	}

	private static RecipeTemplate withAllergens(RecipeTemplate recipe, List<String> allergens) {
		return new RecipeTemplate(recipe.name(), recipe.description(), recipe.category(), recipe.staple(),
				recipe.spicyLevel(), recipe.cookingMinutes(), recipe.servings(), recipe.ingredients(),
				recipe.steps(), allergens, recipe.calories());
	}

	/** Every dish in the library. */
	public List<RecipeTemplate> all() {
		return recipes;
	}

	/** Look a dish up by name, ignoring spaces and case. */
	public RecipeTemplate findByName(String name) {
		if (name == null || name.isBlank()) {
			return null;
		}
		return byName.get(key(name));
	}

	/**
	 * The dishes that fit the user's constraints.
	 *
	 * <p>Three rules are applied: no dish may contain an ingredient the user refuses, no dish may be
	 * spicy when the user asked for no spicy food, and the staple preference rules out the other
	 * kind of staple.
	 *
	 * @param request what the user asked for
	 * @return the eligible dishes, in library order
	 */
	public List<RecipeTemplate> eligible(PlanRequest request) {
		List<RecipeTemplate> result = new ArrayList<>();
		for (RecipeTemplate recipe : recipes) {
			if (containsExcluded(recipe, request.excludedOrEmpty())) {
				continue;
			}
			if (request.avoidSpicyOrDefault()
					&& (!RecipeTemplate.SPICY_NONE.equals(recipe.spicyLevel()) || containsSpicyIngredient(recipe))) {
				continue;
			}
			String staple = request.staplePreference() == null ? RecipeTemplate.STAPLE_NONE
					: request.staplePreference();
			if ("RICE".equals(staple) && RecipeTemplate.STAPLE_NOODLE.equals(recipe.staple())) {
				continue;
			}
			if ("NOODLES".equals(staple) && RecipeTemplate.STAPLE_RICE.equals(recipe.staple())) {
				continue;
			}
			result.add(recipe);
		}
		return result;
	}

	/**
	 * Render the shortlist for the prompt.
	 *
	 * <p>The amounts are part of the line on purpose: the model should copy them instead of
	 * inventing how much of an ingredient a dish needs.
	 *
	 * @param pool the shortlist
	 * @return one line per dish
	 */
	public String digest(List<RecipeTemplate> pool) {
		StringBuilder sb = new StringBuilder();
		int index = 1;
		for (RecipeTemplate recipe : pool) {
			sb.append(index++).append(". ").append(recipe.name())
					.append(" [").append(recipe.category())
					.append(", ").append(spicyLabel(recipe.spicyLevel()))
					.append(", ").append(recipe.cookingMinutes()).append("分钟] 食材：");
			boolean first = true;
			for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
				if (!first) {
					sb.append(',');
				}
				sb.append(amount.name()).append(trim(amount.quantity())).append(amount.unit());
				first = false;
			}
			sb.append('\n');
		}
		return sb.toString();
	}

	/** A stable seed derived from the request, so the same request shortlists the same dishes. */
	public static long seedFor(PlanRequest request) {
		long seed = 1125899906842597L;
		seed = seed * 31 + request.daysOrDefault();
		seed = seed * 31 + request.mealsPerDayOrDefault();
		seed = seed * 31 + request.servingsOrDefault();
		seed = seed * 31 + (request.avoidSpicyOrDefault() ? 1 : 0);
		seed = seed * 31 + String.valueOf(request.budget()).hashCode();
		seed = seed * 31 + String.valueOf(request.preferencesOrEmpty()).hashCode();
		seed = seed * 31 + String.valueOf(request.excludedOrEmpty()).hashCode();
		seed = seed * 31 + String.valueOf(request.staplePreference()).hashCode();
		return seed;
	}

	private boolean containsExcluded(RecipeTemplate recipe, List<String> excluded) {
		for (String forbidden : excluded) {
			if (forbidden == null || forbidden.isBlank()) {
				continue;
			}
			Set<String> forbiddenForms = aliasIndex.getOrDefault(key(forbidden), Set.of(key(forbidden)));
			for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
				Set<String> ingredientForms = aliasIndex.getOrDefault(key(amount.name()), Set.of(key(amount.name())));
				if (forbiddenForms.stream().anyMatch(ingredientForms::contains)) {
					return true;
				}
			}
		}
		return false;
	}

	/** Whether any ingredient of this dish is on the spicy list from the rules file. */
	private boolean containsSpicyIngredient(RecipeTemplate recipe) {
		for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
			for (String keyword : spicyIngredients) {
				if (amount.name().contains(keyword)) {
					return true;
				}
			}
		}
		return false;
	}

	/** Allergen groups this dish contains, derived from the rules file. */
	private List<String> allergensOf(RecipeTemplate recipe) {
		Set<String> found = new LinkedHashSet<>();
		for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
			for (Map.Entry<String, List<String>> rule : allergenRules.entrySet()) {
				for (String keyword : rule.getValue()) {
					if (amount.name().contains(keyword)) {
						found.add(rule.getKey());
						break;
					}
				}
			}
		}
		return List.copyOf(found);
	}

	/** Dietary rules as read from {@code data/dietary-rules.json}. */
	private record DietaryRules(Map<String, List<String>> allergens, Set<String> spicyIngredients) {
	}

	private static Map<String, Set<String>> loadAliases(ObjectMapper objectMapper) {
		Map<String, List<String>> raw;
		try (InputStream input = RecipeLibrary.class.getResourceAsStream(ALIAS_RESOURCE)) {
			if (input == null) {
				return Map.of();
			}
			raw = objectMapper.readValue(input, new TypeReference<>() {
			});
		}
		catch (IOException ex) {
			throw new IllegalStateException("食材别名 " + ALIAS_RESOURCE + " 读取失败", ex);
		}
		Map<String, Set<String>> index = new HashMap<>();
		raw.forEach((canonical, aliases) -> {
			Set<String> group = new LinkedHashSet<>();
			group.add(key(canonical));
			if (aliases != null) {
				for (String alias : aliases) {
					group.add(key(alias));
				}
			}
			for (String member : group) {
				index.put(member, group);
			}
		});
		return index;
	}

	private static DietaryRules loadRules(ObjectMapper objectMapper) {
		Map<String, Object> raw;
		try (InputStream input = RecipeLibrary.class.getResourceAsStream(RULES_RESOURCE)) {
			if (input == null) {
				return new DietaryRules(Map.of(), Set.of());
			}
			raw = objectMapper.readValue(input, new TypeReference<>() {
			});
		}
		catch (IOException ex) {
			throw new IllegalStateException("忌口规则 " + RULES_RESOURCE + " 读取失败", ex);
		}
		Map<String, List<String>> allergens = new LinkedHashMap<>();
		if (raw.get("allergens") instanceof Map<?, ?> map) {
			map.forEach((group, keywords) -> {
				if (keywords instanceof List<?> list) {
					allergens.put(String.valueOf(group), list.stream().map(String::valueOf).toList());
				}
			});
		}
		Set<String> spicy = new LinkedHashSet<>();
		if (raw.get("spicyIngredients") instanceof List<?> list) {
			list.forEach(item -> spicy.add(String.valueOf(item)));
		}
		return new DietaryRules(allergens, spicy);
	}

	private static String spicyLabel(String spicyLevel) {
		return switch (spicyLevel) {
			case "mild" -> "微辣";
			case "medium" -> "中辣";
			case "hot" -> "重辣";
			default -> "不辣";
		};
	}

	private static String trim(double value) {
		String text = String.format(Locale.ROOT, "%.2f", value);
		if (text.endsWith(".00")) {
			return text.substring(0, text.length() - 3);
		}
		if (text.endsWith("0")) {
			return text.substring(0, text.length() - 1);
		}
		return text;
	}

	private static String key(String name) {
		return name.trim().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
	}

	private static List<RecipeTemplate> load(ObjectMapper objectMapper) {
		try (InputStream input = RecipeLibrary.class.getResourceAsStream(RESOURCE)) {
			if (input == null) {
				throw new IllegalStateException("找不到菜谱库资源 " + RESOURCE);
			}
			Map<String, List<RecipeTemplate>> parsed = objectMapper.readValue(input, new TypeReference<>() {
			});
			List<RecipeTemplate> loaded = parsed.get("recipes");
			if (loaded == null || loaded.isEmpty()) {
				throw new IllegalStateException("菜谱库 " + RESOURCE + " 里没有菜品");
			}
			return List.copyOf(loaded);
		}
		catch (IOException ex) {
			throw new IllegalStateException("菜谱库 " + RESOURCE + " 读取失败", ex);
		}
	}
}
