package com.mealplanner.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.RecipeTemplate;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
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

	private final List<RecipeTemplate> recipes;

	private final Map<String, RecipeTemplate> byName;

	public RecipeLibrary(ObjectMapper objectMapper) {
		this.recipes = load(objectMapper);
		Map<String, RecipeTemplate> index = new LinkedHashMap<>();
		for (RecipeTemplate recipe : recipes) {
			index.put(key(recipe.name()), recipe);
		}
		this.byName = Collections.unmodifiableMap(index);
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
			if (request.avoidSpicyOrDefault() && !RecipeTemplate.SPICY_NONE.equals(recipe.spicyLevel())) {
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

	private static boolean containsExcluded(RecipeTemplate recipe, List<String> excluded) {
		for (String forbidden : excluded) {
			if (forbidden == null || forbidden.isBlank()) {
				continue;
			}
			for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
				if (amount.name().contains(forbidden.trim()) || forbidden.trim().contains(amount.name())) {
					return true;
				}
			}
		}
		return false;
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
