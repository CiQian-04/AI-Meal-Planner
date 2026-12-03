package com.mealplanner.model;

import java.util.List;

/**
 * One dish from the curated recipe library.
 *
 * <p>Unlike {@link Recipe} - which is whatever the model produced - a template is authored data:
 * its amounts are known to be absolute values in a base unit, so a menu built from the library
 * never has to guess how much of something a dish needs.
 *
 * @param name dish name, e.g. "清炒西兰花"
 * @param description one line describing the dish
 * @param category "main", "side" or "soup"
 * @param staple which kind of staple the dish carries: "NONE", "RICE" or "NOODLE"
 * @param spicyLevel "none", "mild", "medium" or "hot"
 * @param cookingMinutes how long the dish takes
 * @param servings how many people the amounts below are written for
 * @param ingredients the amounts, always absolute and in a base unit
 * @param steps how to cook it
 * @param allergens allergen groups this dish contains, e.g. "海鲜", "蛋类"
 * @param calories rough energy per serving in kcal, {@code null} when not estimated
 */
public record RecipeTemplate(
		String name,
		String description,
		String category,
		String staple,
		String spicyLevel,
		int cookingMinutes,
		int servings,
		List<IngredientAmount> ingredients,
		List<String> steps,
		List<String> allergens,
		Integer calories) {

	/** Normalise the optional fields so callers never have to null-check them. */
	public RecipeTemplate {
		allergens = allergens == null ? List.of() : List.copyOf(allergens);
	}

	/** A dish that carries no staple. */
	public static final String STAPLE_NONE = "NONE";

	/** A dish built around rice. */
	public static final String STAPLE_RICE = "RICE";

	/** A dish built around noodles or dough. */
	public static final String STAPLE_NOODLE = "NOODLE";

	/** A dish without any spicy ingredient. */
	public static final String SPICY_NONE = "none";

	/**
	 * One ingredient of a library dish.
	 *
	 * @param name ingredient name
	 * @param quantity absolute amount for {@link RecipeTemplate#servings()} people
	 * @param unit base unit: g, ml or a counting unit
	 */
	public record IngredientAmount(String name, double quantity, String unit) {
	}

	/**
	 * Scale the amounts to a different number of eaters.
	 *
	 * @param targetServings how many people the dish should feed
	 * @return the same dish with the amounts multiplied by the ratio
	 */
	public RecipeTemplate scaledTo(int targetServings) {
		if (targetServings <= 0 || servings <= 0 || targetServings == servings) {
			return this;
		}
		double factor = (double) targetServings / servings;
		List<IngredientAmount> scaled = ingredients.stream()
				.map(amount -> new IngredientAmount(amount.name(),
						round(amount.quantity() * factor), amount.unit()))
				.toList();
		return new RecipeTemplate(name, description, category, staple, spicyLevel, cookingMinutes,
				targetServings, scaled, steps, allergens, calories);
	}

	/**
	 * Scale the amounts down, used when the plan has to fit into a tight budget.
	 *
	 * @param share the share of the authored amounts to keep, between 0 and 1
	 * @return the same dish with the amounts multiplied by the share
	 */
	public RecipeTemplate scaledPortions(double share) {
		if (share >= 0.999 || share <= 0) {
			return this;
		}
		List<IngredientAmount> scaled = ingredients.stream()
				.map(amount -> new IngredientAmount(amount.name(),
						round(amount.quantity() * share), amount.unit()))
				.toList();
		return new RecipeTemplate(name, description, category, staple, spicyLevel, cookingMinutes,
				servings, scaled, steps, allergens, calories);
	}

	/** Turn this template into the recipe shape the rest of the application works with. */
	public Recipe toRecipe() {
		List<Ingredient> converted = ingredients.stream()
				.map(amount -> new Ingredient(amount.name(), round(amount.quantity()), amount.unit(), null))
				.toList();
		return new Recipe(name, description, cookingMinutes, servings, category, spicyLevel, converted, steps);
	}

	private static double round(double value) {
		return Math.round(value * 100.0) / 100.0;
	}
}
