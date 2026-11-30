package com.mealplanner.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * Result returned by the {@code lookupIngredientPrice} tool.
 *
 * <p>Two different things live in this record and they must not be mixed up:
 *
 * <ul>
 * <li>{@code unit} + {@code unitPrice} + {@code source} + {@code priceDate} describe the price the
 * shopping list is actually priced with - a supermarket pack such as {@code 500g} or {@code 10个}.</li>
 * <li>{@code officialPricePerKg} + {@code officialPriceDate} describe the wholesale reference price
 * published by the Ministry of Agriculture. It is quoted per kilogram for every product, so it can
 * only be converted into a pack price when that pack is weighed as well. When it cannot, the
 * reference is kept here and the pack price is left untouched - replacing a countable pack such as
 * {@code 鸡蛋 10个} with a weight would make every "3 个" request unpriceable.</li>
 * </ul>
 *
 * @param found whether the ingredient is present in the price database
 * @param name normalized ingredient name
 * @param unit price unit, e.g. "500g" or "10个"
 * @param unitPrice price per {@code unit}, in CNY
 * @param category shopping category, e.g. "肉禽", "蔬菜"
 * @param alternatives nearby ingredients with known prices, useful when the exact match misses
 * @param source where the pack price was published
 * @param priceDate date the pack price applies to, empty for sample prices
 * @param officialPricePerKg official wholesale reference price in CNY per kilogram, empty when the
 * official bulletin does not cover this ingredient
 * @param officialPriceDate publication date of the official reference price
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IngredientPrice(
		boolean found,
		String name,
		String unit,
		double unitPrice,
		String category,
		List<IngredientPrice> alternatives,
		String source,
		String priceDate,
		Double officialPricePerKg,
		String officialPriceDate) {

	public IngredientPrice(boolean found, String name, String unit, double unitPrice, String category,
			List<IngredientPrice> alternatives) {
		this(found, name, unit, unitPrice, category, alternatives, "项目内示例价格", null, null, null);
	}

	public static IngredientPrice notFound(String name, List<IngredientPrice> alternatives) {
		return new IngredientPrice(false, name, "", 0.0, "未知", alternatives, "", null, null, null);
	}
}
