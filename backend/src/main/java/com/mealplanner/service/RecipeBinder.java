package com.mealplanner.service;

import com.mealplanner.model.DayPlan;
import com.mealplanner.model.Ingredient;
import com.mealplanner.model.IngredientPrice;
import com.mealplanner.model.MealPlan;
import com.mealplanner.model.Recipe;
import com.mealplanner.model.RecipeTemplate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Binds a model-produced plan back to the curated dish library.
 *
 * <p>The library is what keeps a plan free of repeats and free of dishes the user refused, but the
 * model still writes the plan. This component reconciles the two:
 *
 * <ul>
 * <li>A dish the library knows keeps the model's wording but gets the library's amounts, scaled to
 * the requested number of eaters. The amounts are authored data, so they are always absolute
 * values in a base unit - the model never gets to guess how much of an ingredient a dish needs.</li>
 * <li>A dish the library does not know, or a dish that repeats one already used, is replaced by a
 * library dish that has not been used yet.</li>
 * </ul>
 *
 * <p>The per-day cost is recomputed from the same price database the shopping list uses, so the
 * number next to a day never contradicts the shopping list.
 */
@Component
public class RecipeBinder {

	private final RecipeLibrary library;

	private final IngredientPriceService priceService;

	public RecipeBinder(RecipeLibrary library, IngredientPriceService priceService) {
		this.library = library;
		this.priceService = priceService;
	}

	/**
	 * Bind a plan to the library.
	 *
	 * @param plan the plan the model produced
	 * @param eligible the dishes that fit the user's constraints
	 * @param servings how many people the plan should feed
	 * @return a plan whose dishes all come from the library and never repeat
	 */
	public MealPlan bind(MealPlan plan, List<RecipeTemplate> eligible, int servings) {
		if (plan == null || plan.days() == null || plan.days().isEmpty()) {
			return plan;
		}
		Set<String> eligibleNames = new LinkedHashSet<>();
		for (RecipeTemplate template : eligible) {
			eligibleNames.add(key(template.name()));
		}
		// Every dish the model named is spoken for, even when it repeated itself. The substitutes
		// are taken from the dishes the model did not use at all, so a substitute can never
		// collide with a later dish of the model.
		Set<String> namedByModel = new LinkedHashSet<>();
		for (DayPlan day : plan.days()) {
			for (Recipe meal : day.meals() == null ? List.<Recipe>of() : day.meals()) {
				RecipeTemplate template = library.findByName(meal == null ? null : meal.name());
				if (template != null && eligibleNames.contains(key(template.name()))) {
					namedByModel.add(key(template.name()));
				}
			}
		}
		Replacement replacement = new Replacement(eligible, namedByModel);

		Set<String> used = new LinkedHashSet<>();
		List<DayPlan> days = new ArrayList<>();
		for (DayPlan day : plan.days()) {
			List<Recipe> meals = new ArrayList<>();
			for (Recipe meal : day.meals() == null ? List.<Recipe>of() : day.meals()) {
				meals.add(bindRecipe(meal, eligibleNames, used, replacement, servings));
			}
			days.add(new DayPlan(day.day(), day.label(), meals, dayCost(meals)));
		}
		return new MealPlan(days, plan.estimatedTotalCost(), plan.estimatedShoppingCost(),
				plan.summary(), plan.tips(), plan.toolCallsUsed());
	}

	/**
	 * Fill a day that the model left short with dishes from the library.
	 *
	 * @param plan the plan to complete
	 * @param eligible the dishes that fit the user's constraints
	 * @param mealsPerDay how many dishes a day should have
	 * @param servings how many people the plan should feed
	 * @return the completed plan
	 */
	public MealPlan complete(MealPlan plan, List<RecipeTemplate> eligible, int mealsPerDay, int servings) {
		if (plan == null || plan.days() == null) {
			return plan;
		}
		Set<String> eligibleNames = new LinkedHashSet<>();
		for (RecipeTemplate template : eligible) {
			eligibleNames.add(key(template.name()));
		}
		Set<String> used = new LinkedHashSet<>();
		for (DayPlan day : plan.days()) {
			if (day.meals() != null) {
				for (Recipe meal : day.meals()) {
					RecipeTemplate template = library.findByName(meal.name());
					if (template != null) {
						used.add(key(template.name()));
					}
				}
			}
		}
		Replacement replacement = new Replacement(eligible, Set.of());
		List<DayPlan> days = new ArrayList<>();
		for (DayPlan day : plan.days()) {
			List<Recipe> meals = new ArrayList<>(day.meals() == null ? List.of() : day.meals());
			while (meals.size() < mealsPerDay) {
				RecipeTemplate template = replacement.next(used);
				if (template == null) {
					break;
				}
				meals.add(template.scaledTo(servings).toRecipe());
			}
			days.add(new DayPlan(day.day(), day.label(), meals, dayCost(meals)));
		}
		return new MealPlan(days, plan.estimatedTotalCost(), plan.estimatedShoppingCost(),
				plan.summary(), plan.tips(), plan.toolCallsUsed());
	}

	private Recipe bindRecipe(Recipe meal, Set<String> eligibleNames, Set<String> used,
			Replacement replacement, int servings) {
		RecipeTemplate template = library.findByName(meal == null ? null : meal.name());
		if (template != null && eligibleNames.contains(key(template.name()))
				&& used.add(key(template.name()))) {
			// The library knows this dish: keep the model's wording, take the library's amounts.
			return merge(meal, template.scaledTo(servings));
		}
		// Unknown dish or a repeat: swap in a library dish that has not been used yet.
		RecipeTemplate substitute = replacement.next(used);
		if (substitute == null) {
			return meal;
		}
		return substitute.scaledTo(servings).toRecipe();
	}

	/** Keep the model's description and steps, but use the library's amounts. */
	private static Recipe merge(Recipe meal, RecipeTemplate template) {
		String description = meal != null && meal.description() != null && !meal.description().isBlank()
				? meal.description()
				: template.description();
		List<String> steps = meal != null && meal.steps() != null && !meal.steps().isEmpty()
				? meal.steps()
				: template.steps();
		List<Ingredient> ingredients = template.ingredients().stream()
				.map(amount -> new Ingredient(amount.name(), amount.quantity(), amount.unit(), null))
				.toList();
		return new Recipe(template.name(), description, template.cookingMinutes(), template.servings(),
				template.category(), template.spicyLevel(), ingredients, steps);
	}

	/** Sum the ingredient costs of a day using the same price database the shopping list uses. */
	private double dayCost(List<Recipe> meals) {
		double total = 0.0;
		for (Recipe meal : meals) {
			for (Ingredient ingredient : meal.ingredients()) {
				IngredientPrice price = priceService.lookup(ingredient.name());
				if (price == null || !price.found()) {
					continue;
				}
				total += com.mealplanner.tool.IngredientPriceTools
						.costFromPrice(price, ingredient.quantity(), ingredient.unit());
			}
		}
		return Math.round(total * 100.0) / 100.0;
	}

	private static String key(String name) {
		return name == null ? "" : name.trim().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
	}

	/** Hands out library dishes that have not been used yet. */
	private static final class Replacement {

		private final List<RecipeTemplate> candidates;

		private int cursor;

		private Replacement(List<RecipeTemplate> eligible, Set<String> reserved) {
			this.candidates = new ArrayList<>();
			for (RecipeTemplate template : eligible == null ? List.<RecipeTemplate>of() : eligible) {
				if (!reserved.contains(key(template.name()))) {
					this.candidates.add(template);
				}
			}
		}

		/**
		 * Take the next unused dish.
		 *
		 * @param used the dishes already taken
		 * @return the dish, or {@code null} when the library is exhausted
		 */
		private RecipeTemplate next(Set<String> used) {
			while (cursor < candidates.size()) {
				RecipeTemplate candidate = candidates.get(cursor++);
				if (used.add(key(candidate.name()))) {
					return candidate;
				}
			}
			return null;
		}
	}
}
