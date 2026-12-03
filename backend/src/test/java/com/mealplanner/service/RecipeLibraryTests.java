package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.PlanRequest;
import com.mealplanner.model.RecipeTemplate;
import com.mealplanner.tool.IngredientPriceTools;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for the curated dish library.
 */
class RecipeLibraryTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	private final RecipeLibrary library = new RecipeLibrary(objectMapper);

	private static PlanRequest request(int days, boolean avoidSpicy, String staple, List<String> excluded) {
		return new PlanRequest(days, avoidSpicy, 100.0, 3, 2, List.of(), excluded, staple);
	}

	@Test
	@DisplayName("菜谱库能正常加载")
	void libraryLoads() {
		assertThat(library.all()).isNotEmpty();
		assertThat(library.all().size()).isGreaterThanOrEqualTo(70);
		assertThat(library.all()).extracting(RecipeTemplate::name).doesNotHaveDuplicates();
	}

	@Test
	@DisplayName("菜谱库的每种食材都在价格库里，不会出现算不出钱的食材")
	void everyLibraryIngredientIsPriced() {
		var prices = new IngredientPriceTools(objectMapper);

		var missing = new java.util.ArrayList<String>();
		for (RecipeTemplate recipe : library.all()) {
			for (RecipeTemplate.IngredientAmount amount : recipe.ingredients()) {
				var price = prices.lookup(amount.name());
				if (price == null || !price.found()) {
					missing.add(recipe.name() + " -> " + amount.name());
				}
			}
		}

		assertThat(missing).isEmpty();
	}

	@Test
	@DisplayName("不吃辣时排除所有辣味菜品")
	void eligibleExcludesSpicyWhenAvoidSpicy() {
		var all = library.all();
		var spicy = all.stream().filter(r -> !"none".equals(r.spicyLevel())).toList();
		assertThat(spicy).isNotEmpty();

		var eligible = library.eligible(request(3, true, "ANY", List.of()));

		assertThat(eligible).extracting(RecipeTemplate::spicyLevel).doesNotContain("mild", "medium", "hot");
		assertThat(eligible).hasSize(all.size() - spicy.size());
	}

	@Test
	@DisplayName("可以吃辣时保留辣味菜品")
	void eligibleKeepsSpicyWhenAllowed() {
		var eligible = library.eligible(request(3, false, "ANY", List.of()));

		assertThat(eligible).hasSize(library.all().size());
	}

	@Test
	@DisplayName("忌口食材相关的菜品被排除")
	void eligibleExcludesForbiddenIngredients() {
		var eligible = library.eligible(request(3, true, "ANY", List.of("鸡胸肉", "排骨")));

		assertThat(eligible).noneMatch(recipe -> recipe.ingredients().stream()
				.anyMatch(amount -> amount.name().contains("鸡胸肉") || amount.name().contains("排骨")));
		assertThat(eligible).isNotEmpty();
	}

	@Test
	@DisplayName("主食偏好排除另一类主食")
	void eligibleRespectsStaplePreference() {
		var rice = library.eligible(request(3, true, "RICE", List.of()));
		var noodles = library.eligible(request(3, true, "NOODLES", List.of()));

		assertThat(rice).noneMatch(recipe -> "NOODLE".equals(recipe.staple()));
		assertThat(noodles).noneMatch(recipe -> "RICE".equals(recipe.staple()));
		assertThat(rice).isNotEmpty();
		assertThat(noodles).isNotEmpty();
	}

	@Test
	@DisplayName("菜单摘要带菜名和食材用量")
	void digestCarriesAmounts() {
		var menu = List.of(library.all().get(0), library.all().get(1));

		String digest = library.digest(menu);

		assertThat(digest).isNotBlank();
		assertThat(digest).contains(menu.get(0).name());
		// 摘要必须带绝对用量，模型才能照抄而不是自己猜
		assertThat(digest).contains("g,");
		assertThat(digest).contains(menu.get(0).ingredients().get(0).name());
	}

	@Test
	@DisplayName("按名称查找菜品，忽略空格与大小写")
	void findByNameIsForgiving() {
		var recipe = library.all().get(0);

		assertThat(library.findByName(recipe.name())).isNotNull();
		assertThat(library.findByName(" " + recipe.name() + " ")).isNotNull();
		assertThat(library.findByName("根本不存在的菜")).isNull();
		assertThat(library.findByName(null)).isNull();
	}

	@Test
	@DisplayName("忌口按别名匹配：说「西红柿」也能排除含「番茄」的菜")
	void eligibleMatchesAliases() {
		var eligible = library.eligible(request(3, true, "ANY", List.of("西红柿")));

		assertThat(eligible).noneMatch(recipe -> recipe.ingredients().stream()
				.anyMatch(amount -> amount.name().contains("西红柿") || amount.name().contains("番茄")));
	}

	@Test
	@DisplayName("过敏原从食材规则推断，含虾的菜标为海鲜")
	void allergensAreDerivedFromIngredients() {
		var shrimpDish = library.all().stream()
				.filter(recipe -> recipe.ingredients().stream()
						.anyMatch(amount -> amount.name().contains("虾")))
				.findFirst();

		assertThat(shrimpDish).isPresent();
		assertThat(shrimpDish.get().allergens()).contains("海鲜");
	}
}
