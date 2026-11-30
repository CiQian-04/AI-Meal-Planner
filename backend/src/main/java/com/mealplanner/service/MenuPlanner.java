package com.mealplanner.service;

import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.RecipeTemplate;
import com.mealplanner.tool.IngredientPriceTools;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Chooses the dishes of a plan so that the shopping trip stays inside the budget.
 *
 * <p>When the model was free to invent dishes it could also keep the budget: it simply picked
 * cheap ones. With a curated library the dishes are fixed, and some of them are expensive - the
 * median dish costs about 15 CNY, so nine of them would already blow a 100 CNY budget. The
 * selection therefore has to be made here, where the prices are known.
 *
 * <p>The dishes are ordered by cost, the affordable prefix is taken, and the dishes are spread
 * evenly across that prefix. Spreading keeps the menu varied instead of picking the same three
 * cheapest dishes every time, while staying inside the budget: any subset of the affordable
 * prefix costs at most as much as the prefix itself.
 */
@Component
public class MenuPlanner {

	/** Share of the budget the menu may use; the rest is left for the things not on the list. */
	private static final double BUDGET_MARGIN = 0.95;

	/** Portions are never cut below this share of the authored amount. */
	private static final double MIN_PORTION_SCALE = 0.5;

	private final IngredientPriceService priceService;

	public MenuPlanner(IngredientPriceService priceService) {
		this.priceService = priceService;
	}

	/**
	 * The dishes of a plan.
	 *
	 * @param dishes the chosen dishes, already scaled to the requested number of eaters
	 * @param portionScale share of the authored amounts that is kept, below 1 when the portions had
	 * to be cut to fit the budget
	 * @param totalCost estimated cost of the chosen dishes
	 */
	public record Menu(List<RecipeTemplate> dishes, double portionScale, double totalCost) {

		/** Whether the portions had to be reduced to stay inside the budget. */
		public boolean portionsReduced() {
			return portionScale < 0.999;
		}
	}

	/**
	 * Pick the dishes for a request.
	 *
	 * @param request what the user asked for
	 * @param eligible the dishes that fit the user's constraints
	 * @return the chosen dishes
	 */
	public Menu select(PlanRequest request, List<RecipeTemplate> eligible) {
		if (eligible == null || eligible.isEmpty()) {
			return new Menu(List.of(), 1.0, 0.0);
		}
		int needed = Math.max(1, request.daysOrDefault() * request.mealsPerDayOrDefault());
		int servings = request.servingsOrDefault();
		double budget = request.budget() == null ? 0.0 : request.budget();

		final int eaters = servings;
		List<RecipeTemplate> byCost = new ArrayList<>(eligible);
		byCost.sort(Comparator.comparingDouble(template -> costOf(template, eaters)));
		double limit = budget * BUDGET_MARGIN;

		// No single dish may cost more than a whole day of the budget.
		double maxDishCost = request.daysOrDefault() > 0 ? budget / request.daysOrDefault() : budget;
		List<RecipeTemplate> pool = new ArrayList<>();
		for (RecipeTemplate template : byCost) {
			if (costOf(template, eaters) <= maxDishCost) {
				pool.add(template);
			}
		}
		if (pool.size() < needed) {
			// Not enough affordable dishes for the whole plan; widen the pool with the cheapest
			// ones left so the plan can still be filled.
			for (RecipeTemplate template : byCost) {
				if (pool.size() >= needed) {
					break;
				}
				if (!pool.contains(template)) {
					pool.add(template);
				}
			}
		}
		if (pool.isEmpty()) {
			pool = new ArrayList<>(byCost.subList(0, Math.min(byCost.size(), 3)));
		}

		// Spread the picks over the pool so the menu keeps a mix of vegetable and meat dishes
		// instead of collapsing onto the cheapest few.
		LinkedHashSet<RecipeTemplate> chosen = new LinkedHashSet<>();
		int picks = Math.min(needed, pool.size());
		for (int i = 0; i < picks; i++) {
			int index = picks == 1 ? 0 : (int) Math.round((double) i * (pool.size() - 1) / (picks - 1));
			chosen.add(pool.get(index));
		}
		for (RecipeTemplate template : pool) {
			if (chosen.size() >= needed) {
				break;
			}
			chosen.add(template);
		}

		// Still over the budget: trade the most expensive dish for a cheaper one that is not on
		// the menu yet.
		chosen = fitIntoBudget(chosen, pool, eaters, limit);

		double total = chosen.stream().mapToDouble(template -> costOf(template, eaters)).sum();
		double scale = 1.0;
		if (budget > 0 && total > limit) {
			scale = Math.max(MIN_PORTION_SCALE, limit / total);
		}
		final double portionScale = scale;
		List<RecipeTemplate> dishes = chosen.stream()
				.map(template -> template.scaledTo(eaters).scaledPortions(portionScale))
				.toList();
		double scaledTotal = total * portionScale;
		return new Menu(dishes, portionScale, Math.round(scaledTotal * 100.0) / 100.0);
	}

	/**
	 * Replace the most expensive dish by a cheaper one until the menu fits into the budget.
	 *
	 * @param chosen the dishes picked so far
	 * @param pool all candidates, ordered by cost
	 * @param eaters how many people the plan feeds
	 * @param limit the budget the menu may use
	 * @return the dishes that fit
	 */
	private LinkedHashSet<RecipeTemplate> fitIntoBudget(LinkedHashSet<RecipeTemplate> chosen,
			List<RecipeTemplate> pool, int eaters, double limit) {
		LinkedHashSet<RecipeTemplate> result = new LinkedHashSet<>(chosen);
		int guard = pool.size() * 2;
		while (guard-- > 0) {
			double total = result.stream().mapToDouble(template -> costOf(template, eaters)).sum();
			if (total <= limit) {
				break;
			}
			RecipeTemplate priciest = null;
			for (RecipeTemplate template : result) {
				if (priciest == null || costOf(template, eaters) > costOf(priciest, eaters)) {
					priciest = template;
				}
			}
			RecipeTemplate cheaper = null;
			for (RecipeTemplate template : pool) {
				if (result.contains(template)) {
					continue;
				}
				if (costOf(template, eaters) < costOf(priciest, eaters)) {
					cheaper = template;
				}
			}
			if (priciest == null || cheaper == null) {
				break;
			}
			result.remove(priciest);
			result.add(cheaper);
		}
		return result;
	}

	/**
	 * What one dish costs for the given number of eaters.
	 *
	 * @param template the dish
	 * @param servings how many people it feeds
	 * @return the cost in CNY, or 0 when the ingredients cannot be priced
	 */
	public double costOf(RecipeTemplate template, int servings) {
		double total = 0.0;
		for (RecipeTemplate.IngredientAmount amount : template.ingredients()) {
			var price = priceService.lookup(amount.name());
			if (price == null || !price.found()) {
				continue;
			}
			double factor = servings <= 0 || template.servings() <= 0
					? 1.0
					: (double) servings / template.servings();
			total += IngredientPriceTools.costFromPrice(price, amount.quantity() * factor, amount.unit());
		}
		return total;
	}
}
