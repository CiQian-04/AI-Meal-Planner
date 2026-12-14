package com.mealplanner.model;

/**
 * A single line on the shopping list.
 *
 * @param name ingredient name
 * @param quantity total quantity to buy
 * @param unit unit of measure
 * @param estimatedCost estimated cost in CNY
 * @param category shopping category
 * @param usedIn recipes that consume this ingredient
 * @param priceSource price origin or reason the line cannot be priced
 * @param priceKnown whether this quantity can be priced
 * @param packCost cost of whole packs for this line
 * @param priceDate publication date of the price, empty for the bundled sample prices
 */
public record ShoppingItem(
		String name,
		double quantity,
		String unit,
		double estimatedCost,
		String category,
		java.util.List<String> usedIn,
		String priceSource,
		String priceDate,
		boolean priceKnown,
		double packCost) {

	/** Short label for a price that comes from the official daily bulletin. */
	public static final String SOURCE_OFFICIAL = "官方批发价";

	/** Short label for a price that comes from the bundled sample database. */
	public static final String SOURCE_SAMPLE = "项目示例价";
}
