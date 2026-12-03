package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The prose the model writes must not carry amounts.
 *
 * <p>The model never sees the merged shopping list, so every figure it writes down is a guess.
 * Rewriting those guesses was tried and abandoned: the text around a number decides what the
 * number means, and a regex cannot tell "整包约需 493 元" from "红烧肉成本约 15 元". So the
 * amounts are removed from the prose and the money is rendered from the structured fields
 * instead.
 */
class CostTextTests {

	private static String strip(String text) {
		return MealPlanService.stripCostFigures(text);
	}

	@Test
	@DisplayName("带货币符号的金额被剥离")
	void stripsSymbolAmounts() {
		String cleaned = strip("3 天共 9 道菜，全部清淡不辣，实测采购成本 ¥93.57");

		assertThat(cleaned).doesNotContain("93.57").doesNotContain("¥");
		assertThat(cleaned).contains("3 天共 9 道菜");
	}

	@Test
	@DisplayName("以「元」结尾的金额被剥离")
	void stripsYuanAmounts() {
		String cleaned = strip("10 天 30 道菜，估算总成本约 360 元，实际按整包采购约需 493 元");

		assertThat(cleaned).doesNotContain("360").doesNotContain("493");
		assertThat(cleaned).contains("10 天 30 道菜");
	}

	@Test
	@DisplayName("单道菜的成本不会被换成总额")
	void doesNotRewritePerDishCosts() {
		// 旧做法会把这里所有数字都换成总额，把「红烧肉成本 15 元」改成「红烧肉成本 148.62 元」。
		String cleaned = strip("红烧肉成本约 15 元，全天总计 150 元");

		assertThat(cleaned).doesNotContain("15").doesNotContain("150").doesNotContain("148");
	}

	@Test
	@DisplayName("预算数字同样被剥离，避免模型复述错预算")
	void stripsBudgetFigures() {
		String cleaned = strip("预算 100 元以内可以搞定全部采购");

		assertThat(cleaned).doesNotContain("100");
		assertThat(cleaned).contains("预算").contains("以内可以搞定全部采购");
	}

	@Test
	@DisplayName("剥离后不会留下多余标点或空括号")
	void tidiesUpLeftovers() {
		String cleaned = strip("实测采购成本 ¥93.57，清淡不辣。");

		assertThat(cleaned).doesNotContain("（）").doesNotContain("()");
		assertThat(cleaned).doesNotContain("，,").doesNotContain("。。");
		assertThat(cleaned).isEqualTo("清淡不辣。");
	}

	@Test
	@DisplayName("金额剥离后不会留下「实测采购成本」这种半句话")
	void dropsDanglingCostLeadIn() {
		String cleaned = strip("3 天共 9 道菜，全部清淡不辣，实测采购成本 ¥93.57");

		assertThat(cleaned).isEqualTo("3 天共 9 道菜，全部清淡不辣");
	}

	@Test
	@DisplayName("不含金额的文案原样保留")
	void keepsTextWithoutAmounts() {
		String summary = "三天三菜一汤，全部清淡下饭";

		assertThat(strip(summary)).isEqualTo(summary);
	}

	@Test
	@DisplayName("空文案原样返回")
	void handlesBlankText() {
		assertThat(strip(null)).isNull();
		assertThat(strip("   ")).isEqualTo("   ");
	}

	@Test
	@DisplayName("tips 被剥离金额并补上后端算出的权威金额")
	void tipsGetTheAuthoritativeCostLine() {
		List<String> tips = MealPlanService.tipsWithCostLine(
				List.of("整包采购约需 493 元", "建议提前泡豆子"), 93.57, 150.00, 0);

		assertThat(tips).hasSize(3);
		assertThat(tips.get(0)).doesNotContain("493");
		assertThat(tips.get(1)).isEqualTo("建议提前泡豆子");
		// 最后一行由后端写，金额一定是对的
		assertThat(tips.get(2)).contains("93.57").contains("150.00");
	}

	@Test
	@DisplayName("tips 里全是金额时不会留下空条目")
	void dropsTipsThatBecomeEmpty() {
		List<String> tips = MealPlanService.tipsWithCostLine(List.of("¥50 元"), 93.57, 150.00, 0);

		assertThat(tips).hasSize(1);
		assertThat(tips.get(0)).contains("93.57");
	}

	@Test
	@DisplayName("有缺价项时成本行明确标注结论不完整")
	void costLineFlagsIncompleteBudget() {
		List<String> tips = MealPlanService.tipsWithCostLine(List.of(), 93.57, 150.00, 2);

		assertThat(tips).hasSize(1);
		assertThat(tips.get(0))
				.contains("已知成本")
				.contains("93.57")
				.contains("2 项")
				.contains("不完整");
	}
}
