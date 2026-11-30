package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.RecipeTemplate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for the budget aware dish selection.
 */
class MenuPlannerTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	private final RecipeLibrary library = new RecipeLibrary(objectMapper);

	private final MenuPlanner planner = new MenuPlanner(
			new IngredientPriceService(new com.mealplanner.tool.IngredientPriceTools(objectMapper), objectMapper));

	private static PlanRequest request(int days, double budget, int servings) {
		return new PlanRequest(days, true, budget, 3, servings, List.of(), List.of(), "ANY");
	}

	@Test
	@DisplayName("选出的菜数量与需求一致，且互不重复")
	void selectsTheRequestedNumberOfDishes() {
		var eligible = library.eligible(request(3, 100.0, 2));

		var menu = planner.select(request(3, 100.0, 2), eligible);

		assertThat(menu.dishes()).hasSize(9);
		assertThat(menu.dishes()).extracting(RecipeTemplate::name).doesNotHaveDuplicates();
	}

	@Test
	@DisplayName("选出的菜在预算之内")
	void staysInsideTheBudget() {
		var request = request(3, 100.0, 2);
		var eligible = library.eligible(request);

		var menu = planner.select(request, eligible);

		// 菜单成本是各道菜成本之和，合并同类食材后的实际采购成本只会更低。
		assertThat(menu.totalCost()).isLessThanOrEqualTo(100.0);
	}

	@Test
	@DisplayName("预算很紧时缩小份量，而不是硬超预算")
	void shrinksPortionsWhenTheBudgetIsTight() {
		var request = request(7, 60.0, 2);
		var eligible = library.eligible(request);

		var menu = planner.select(request, eligible);

		assertThat(menu.dishes()).hasSize(21);
		assertThat(menu.portionsReduced()).isTrue();
		assertThat(menu.totalCost()).isLessThanOrEqualTo(60.0);
	}

	@Test
	@DisplayName("预算宽裕时不缩小份量")
	void keepsFullPortionsWhenTheBudgetAllows() {
		var request = request(3, 5000.0, 2);
		var eligible = library.eligible(request);

		var menu = planner.select(request, eligible);

		assertThat(menu.portionsReduced()).isFalse();
		assertThat(menu.portionScale()).isEqualTo(1.0);
	}

	@Test
	@DisplayName("不同请求选出的菜不一样，但都必须在预算内")
	void differentRequestsGetDifferentMenus() {
		var first = planner.select(request(3, 100.0, 2), library.eligible(request(3, 100.0, 2)));
		var second = planner.select(request(3, 120.0, 2), library.eligible(request(3, 120.0, 2)));

		assertThat(first.dishes()).extracting(RecipeTemplate::name)
				.isNotEqualTo(second.dishes().stream().map(RecipeTemplate::name).toList());
		assertThat(first.totalCost()).isLessThanOrEqualTo(100.0);
		assertThat(second.totalCost()).isLessThanOrEqualTo(120.0);
	}

	@Test
	@DisplayName("选出的菜都来自合格集合，不含忌口与辣味菜")
	void onlySelectsEligibleDishes() {
		var request = new PlanRequest(3, true, 100.0, 3, 2, List.of(), List.of("鸡胸肉"), "ANY");
		var eligible = library.eligible(request);

		var menu = planner.select(request, eligible);

		assertThat(menu.dishes()).allSatisfy(dish -> {
			assertThat(eligible).contains(dish);
			assertThat(dish.spicyLevel()).isEqualTo("none");
			// 鸡蛋不是鸡肉，忌口鸡胸肉不应该把鸡蛋也排除掉
			assertThat(dish.ingredients()).noneMatch(amount -> amount.name().contains("鸡胸肉"));
		});
	}

	@Test
	@DisplayName("单道菜的成本按人数换算")
	void dishCostScalesWithServings() {
		var eligible = library.eligible(request(3, 1000.0, 2));
		var dish = eligible.get(0);

		double forTwo = planner.costOf(dish, 2);
		double forFour = planner.costOf(dish, 4);

		assertThat(forTwo).isGreaterThan(0.0);
		assertThat(forFour).isCloseTo(forTwo * 2, org.assertj.core.data.Offset.offset(0.01));
	}

	@Test
	@DisplayName("没有合格菜品时返回空菜单而不是抛异常")
	void handlesEmptyEligibleSet() {
		var menu = planner.select(request(3, 100.0, 2), List.of());

		assertThat(menu.dishes()).isEmpty();
		assertThat(menu.totalCost()).isZero();
	}
}
