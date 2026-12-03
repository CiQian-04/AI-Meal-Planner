package com.mealplanner.model;

import java.util.List;

/**
 * Full response returned to the frontend.
 *
 * @param plan the generated meal plan
 * @param shoppingList merged shopping list ready for export
 * @param toolCalls the function calls the model actually made, for transparency
 * @param requestEcho the normalized request that produced this plan
 * @param shoppingPackCost what the shopping trip costs when everything is bought in whole packs
 * @param priceSummary where the prices of this shopping list came from
 * @param costSummary what the amounts mean: known cost, missing prices, and whether the budget
 * conclusion is complete
 */
public record PlanResponse(
		MealPlan plan,
		List<ShoppingItem> shoppingList,
		List<ToolInvocation> toolCalls,
		PlanRequest requestEcho,
		double shoppingPackCost,
		PriceSourceSummary priceSummary,
		CostSummary costSummary) {

	/**
	 * A single function call made by the model.
	 *
	 * @param tool name of the invoked tool
	 * @param arguments the raw JSON arguments the model passed
	 * @param result a short preview of the tool result
	 */
	public record ToolInvocation(String tool, String arguments, String result) {
	}

	/**
	 * How many shopping list lines were priced from the official bulletin and how many still use
	 * the bundled sample prices.
	 *
	 * <p>The application must not claim that all prices are official when only a handful are, so the
	 * counts are part of the response and the UI renders them.
	 *
	 * @param officialCount lines priced from the Ministry of Agriculture bulletin
	 * @param sampleCount lines that still use the bundled sample price
	 * @param latestOfficialDate publication date of the most recent official price used
	 */
	public record PriceSourceSummary(int officialCount, int sampleCount, int unknownCount, String latestOfficialDate) {

		/** Total number of priced lines. */
		public int totalCount() {
			return officialCount + sampleCount;
		}
	}

	/**
	 * What the amounts in this response actually mean.
	 *
	 * <p>{@code knownCost} only sums the lines that have a price, so a plan with missing prices is
	 * cheaper on paper than it will be at the shop. {@code complete} says whether every line could
	 * be priced; the UI uses it to avoid presenting a partial sum as a finished budget.
	 *
	 * @param knownCost sum of the priced lines, at the amounts actually used
	 * @param knownPackCost sum of the priced lines when bought in whole packs
	 * @param unknownCount lines without a usable price
	 * @param complete whether every line has a price
	 * @param basis which figure the budget is compared with: {@code exact} (amounts used) or
	 * {@code pack} (whole packs)
	 */
	public record CostSummary(double knownCost, double knownPackCost, int unknownCount, boolean complete,
			String basis) {
	}
}
