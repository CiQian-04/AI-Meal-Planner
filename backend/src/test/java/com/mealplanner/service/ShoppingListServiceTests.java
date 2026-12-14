package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.DayPlan;
import com.mealplanner.model.Ingredient;
import com.mealplanner.model.MealPlan;
import com.mealplanner.model.Recipe;
import com.mealplanner.model.ShoppingItem;
import com.mealplanner.tool.IngredientPriceTools;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for shopping list generation: duplicate merging and cost calculation.
 */
class ShoppingListServiceTests {

	private ShoppingListService service;

	@BeforeEach
	void setUp() {
		ObjectMapper mapper = new ObjectMapper();
		IngredientPriceTools tools = new IngredientPriceTools(mapper);
		service = new ShoppingListService(new IngredientPriceService(tools, mapper));
	}

	private Recipe recipe(String name, Ingredient... ingredients) {
		return new Recipe(name, "", 20, 2, "main", "none", List.of(ingredients), List.of("炒"));
	}

	private MealPlan plan(Recipe... recipes) {
		DayPlan day = new DayPlan(1, "第一天", List.of(recipes), 0.0);
		return new MealPlan(List.of(day), 0.0, 0.0, "测试", List.of(), List.of());
	}

	@Test
	void stockedIngredientsKeepRecipeAmountsButDoNotNeedPurchasing() {
		var meal = recipe("番茄炒蛋", new Ingredient("番茄", 200, "g", null),
				new Ingredient("鸡蛋", 3, "个", null));
		var shopping = service.buildDetailed(plan(meal), List.of("番茄", "鸡蛋"));
		assertThat(shopping.items()).isEmpty();
		assertThat(shopping.exactCost()).isZero();
		assertThat(shopping.packCost()).isZero();
		assertThat(meal.ingredients()).hasSize(2);
	}

	@Test
	@DisplayName("重复食材合并为一行，数量累加")
	void duplicateIngredientsAreMerged() {
		MealPlan plan = plan(
				recipe("宫保鸡丁", new Ingredient("鸡胸肉", 300, "g", null), new Ingredient("番茄", 200, "g", null)),
				recipe("番茄炒蛋", new Ingredient("番茄", 200, "g", null), new Ingredient("鸡蛋", 3, "个", null)));

		List<ShoppingItem> items = service.build(plan);

		ShoppingItem tomato = items.stream().filter(i -> i.name().equals("番茄")).findFirst().orElseThrow();
		assertThat(tomato.quantity()).isEqualTo(400.0);
		assertThat(tomato.usedIn()).containsExactlyInAnyOrder("宫保鸡丁", "番茄炒蛋");
		assertThat(items).hasSize(3);
	}

	@Test
	@DisplayName("购物清单成本按价格库换算")
	void shoppingCostUsesPriceDatabase() {
		MealPlan plan = plan(recipe("宫保鸡丁", new Ingredient("鸡胸肉", 500, "g", null)));

		List<ShoppingItem> items = service.build(plan);

		// 鸡胸肉 9.90 / 500g -> 500g = 9.90
		assertThat(items.get(0).estimatedCost()).isEqualTo(9.90);
		assertThat(service.totalCost(items)).isEqualTo(9.90);
	}

	@Test
	@DisplayName("未知食材成本为 0 且分类为未知")
	void unknownIngredientHasZeroCost() {
		MealPlan plan = plan(recipe("神秘料理", new Ingredient("龙须凤爪", 100, "g", null)));

		List<ShoppingItem> items = service.build(plan);

		assertThat(items.get(0).estimatedCost()).isZero();
		assertThat(items.get(0).category()).isEqualTo("未知");
		assertThat(items.get(0).priceKnown()).isFalse();
	}

	@Test
	@DisplayName("克和个分行，无法换算的行标记缺价")
	void incompatibleUnitsAreSeparated() {
		MealPlan plan = plan(
				recipe("菜一", new Ingredient("番茄", 200, "g", null)),
				recipe("菜二", new Ingredient("番茄", 1, "个", null)));

		List<ShoppingItem> items = service.build(plan);

		ShoppingItem tomato = items.stream().filter(i -> i.name().equals("番茄")).findFirst().orElseThrow();
		assertThat(tomato.quantity()).isEqualTo(200.0);
		assertThat(items).hasSize(2);
		assertThat(items.get(1).unit()).isEqualTo("个");
		assertThat(items.get(1).priceKnown()).isFalse();
		assertThat(items.get(1).priceSource()).isEqualTo("单位不匹配");
	}

	@Test
	@DisplayName("模型回显包装规格时按整包计价")
	void packSizedUnitsArePricedAsWholePacks() {
		MealPlan plan = plan(recipe("清蒸鲈鱼", new Ingredient("鲈鱼", 1.0, "500g", null)));

		List<ShoppingItem> items = service.build(plan);

		assertThat(items.get(0).estimatedCost()).isEqualTo(28.00);
	}

	@Test
	@DisplayName("整包采购成本按整包向上取整")
	void packCostRoundsUpToWholePacks() {
		// 鸡腿 12.50/500g，需要 1250g -> 3 包 = 37.50，按比例只有 31.25
		MealPlan plan = plan(recipe("可乐鸡腿", new Ingredient("鸡腿", 1250, "g", null)));

		ShoppingListService.ShoppingList shopping = service.buildDetailed(plan);

		assertThat(shopping.exactCost()).isEqualTo(31.25);
		assertThat(shopping.packCost()).isEqualTo(37.50);
		assertThat(shopping.items().get(0).packCost()).isEqualTo(37.50);
		assertThat(shopping.items().get(0).estimatedCost()).isEqualTo(31.25);
	}

	@Test
	@DisplayName("单位族对不上时不产生错误金额")
	void mismatchedUnitsDoNotProduceAWrongPrice() {
		MealPlan plan = plan(recipe("神秘料理", new Ingredient("番茄", 2, "个", null)));

		List<ShoppingItem> items = service.build(plan);

		assertThat(items.get(0).estimatedCost()).isZero();
	}
}
