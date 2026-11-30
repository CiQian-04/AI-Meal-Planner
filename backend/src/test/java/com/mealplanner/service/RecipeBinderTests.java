package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.DayPlan;
import com.mealplanner.model.Ingredient;
import com.mealplanner.model.MealPlan;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.Recipe;
import com.mealplanner.model.RecipeTemplate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for binding a model-produced plan back to the dish library.
 */
class RecipeBinderTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	private final RecipeLibrary library = new RecipeLibrary(objectMapper);

	private final RecipeBinder binder = new RecipeBinder(library,
			new IngredientPriceService(new com.mealplanner.tool.IngredientPriceTools(objectMapper), objectMapper));

	private static PlanRequest request() {
		return new PlanRequest(3, true, 100.0, 3, 2, List.of(), List.of(), "ANY");
	}

	private static Recipe recipe(String name, Ingredient... ingredients) {
		return new Recipe(name, "模型写的描述", 20, 2, "main", "none", List.of(ingredients), List.of("第一步"));
	}

	private static MealPlan planOf(Recipe... meals) {
		return new MealPlan(List.of(new DayPlan(1, "第1天", List.of(meals), 0.0)), 0.0, 0.0, "总结", List.of(), List.of());
	}

	@Test
	@DisplayName("库里的菜品保留模型的文案，用量改用菜谱库的权威值")
	void knownDishKeepsWordingButUsesLibraryAmounts() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);
		var modelDish = recipe(template.name(),
				new Ingredient(template.ingredients().get(0).name(), 9999, "g", null));

		var bound = binder.bind(planOf(modelDish), eligible, 2);

		Recipe result = bound.days().get(0).meals().get(0);
		assertThat(result.name()).isEqualTo(template.name());
		assertThat(result.description()).isEqualTo("模型写的描述");
		assertThat(result.ingredients().get(0).quantity())
				.isEqualTo(template.ingredients().get(0).quantity());
		assertThat(result.ingredients().get(0).quantity()).isNotEqualTo(9999.0);
	}

	@Test
	@DisplayName("模型自创的菜品被换成菜谱库里的菜")
	void unknownDishIsReplaced() {
		var eligible = library.eligible(request());

		var bound = binder.bind(planOf(recipe("外星料理", new Ingredient("不明食材", 100, "g", null))), eligible, 2);

		Recipe result = bound.days().get(0).meals().get(0);
		assertThat(result.name()).isNotEqualTo("外星料理");
		assertThat(library.findByName(result.name())).isNotNull();
	}

	@Test
	@DisplayName("重复的菜品会被换成另一道菜")
	void repeatedDishIsReplaced() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);

		var bound = binder.bind(planOf(
				recipe(template.name(), new Ingredient(template.ingredients().get(0).name(), 100, "g", null)),
				recipe(template.name(), new Ingredient(template.ingredients().get(0).name(), 100, "g", null))),
				eligible, 2);

		List<String> names = bound.days().get(0).meals().stream().map(Recipe::name).toList();
		assertThat(names).hasSize(2);
		assertThat(names.get(0)).isNotEqualTo(names.get(1));
	}

	@Test
	@DisplayName("整份菜单都不会出现重复菜名")
	void wholePlanHasNoDuplicates() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);
		Recipe duplicate = recipe(template.name(),
				new Ingredient(template.ingredients().get(0).name(), 100, "g", null));
		Recipe other = recipe(eligible.get(1).name(),
				new Ingredient(eligible.get(1).ingredients().get(0).name(), 100, "g", null));

		var bound = binder.bind(planOf(duplicate, duplicate, other, duplicate), eligible, 2);

		List<String> names = bound.days().get(0).meals().stream().map(Recipe::name).toList();
		assertThat(names).doesNotHaveDuplicates();
	}

	@Test
	@DisplayName("用量按用餐人数等比放大")
	void amountsScaleWithServings() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);
		double base = template.ingredients().get(0).quantity();

		var bound = binder.bind(planOf(recipe(template.name(),
				new Ingredient(template.ingredients().get(0).name(), 1, "g", null))), eligible, 4);

		double scaled = bound.days().get(0).meals().get(0).ingredients().get(0).quantity();
		assertThat(scaled).isEqualTo(Math.round(base * 2 * 100.0) / 100.0);
	}

	@Test
	@DisplayName("菜量不足时用菜谱库补齐")
	void shortDayIsCompleted() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);

		var bound = binder.complete(planOf(recipe(template.name(),
				new Ingredient(template.ingredients().get(0).name(), 100, "g", null))), eligible, 3, 2);

		assertThat(bound.days().get(0).meals()).hasSize(3);
		assertThat(bound.days().get(0).meals().stream().map(Recipe::name).distinct().count()).isEqualTo(3);
	}

	@Test
	@DisplayName("每天的预估成本按价格库重新计算")
	void dayCostIsRecomputed() {
		var eligible = library.eligible(request());
		var template = eligible.get(0);

		var bound = binder.bind(planOf(recipe(template.name(),
				new Ingredient(template.ingredients().get(0).name(), 100, "g", null))), eligible, 2);

		assertThat(bound.days().get(0).estimatedCost()).isGreaterThan(0.0);
	}

	@Test
	@DisplayName("空菜单原样返回")
	void emptyPlanIsUntouched() {
		assertThat(binder.bind(null, List.of(), 2)).isNull();

		var empty = new MealPlan(new ArrayList<>(), 0.0, 0.0, "总结", List.of(), List.of());
		assertThat(binder.bind(empty, List.of(), 2)).isSameAs(empty);
	}

	@Test
	@DisplayName("菜谱库里的菜都能换算成钱")
	void everyLibraryDishIsPriceable() {
		var prices = new com.mealplanner.tool.IngredientPriceTools(objectMapper);

		for (RecipeTemplate template : library.all()) {
			for (RecipeTemplate.IngredientAmount amount : template.ingredients()) {
				var price = prices.lookup(amount.name());
				assertThat(price).as("食材 %s 的价格", amount.name()).isNotNull();
				assertThat(com.mealplanner.tool.IngredientPriceTools.costFromPrice(price, amount.quantity(), amount.unit()))
						.as("%s 中 %s 的成本", template.name(), amount.name())
						.isGreaterThan(0.0);
			}
		}
	}
}
