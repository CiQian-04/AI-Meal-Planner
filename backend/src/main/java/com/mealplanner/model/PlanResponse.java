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
 */
public record PlanResponse(
		MealPlan plan,
		List<ShoppingItem> shoppingList,
		List<ToolInvocation> toolCalls,
		PlanRequest requestEcho,
		double shoppingPackCost,
		PriceSourceSummary priceSummary) {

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
}
