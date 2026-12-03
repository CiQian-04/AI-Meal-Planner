package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.tool.IngredientPriceTools;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for the Ministry of Agriculture price import.
 *
 * <p>The import rewrites entries of the shared price database, so it has to be checked that it can
 * never make an ingredient unpriceable.
 */
class MoAWholesalePriceSyncTests {

	private final ObjectMapper objectMapper = new ObjectMapper();
	private final IngredientPriceTools tools = new IngredientPriceTools(objectMapper);

	@Test
	@DisplayName("从日报文本中解析出按公斤报价的单品")
	void parsesPublishedPrices() {
		String bulletin = """
				今日蔬菜价格：
				猪肉平均价格为 22.30 元/公斤
				牛肉平均价格为 60.00 元/公斤
				鸡蛋平均价格为 11.10 元/公斤
				白条鸡平均价格为 15.80 元/公斤
				鲫鱼平均价格为 24.00 元/公斤
				大带鱼平均价格为 40.00 元/公斤
				其他信息：今日市场总体平稳。
				""";

		var prices = MoAWholesalePriceSync.parsePrices(bulletin);

		assertThat(prices).hasSize(6);
		assertThat(prices).extracting(MoAWholesalePriceSync.PublishedPrice::name)
				.containsExactly("猪肉", "牛肉", "鸡蛋", "白条鸡", "鲫鱼", "大带鱼");
		assertThat(prices).extracting(MoAWholesalePriceSync.PublishedPrice::yuanPerKg)
				.containsExactly(22.30, 60.00, 11.10, 15.80, 24.00, 40.00);
	}

	@Test
	@DisplayName("日报文本里没有可识别价格时返回空列表")
	void parsesNothingFromUnrelatedText() {
		assertThat(MoAWholesalePriceSync.parsePrices("今天没有价格数据")).isEmpty();
		assertThat(MoAWholesalePriceSync.parsePrices("")).isEmpty();
		assertThat(MoAWholesalePriceSync.parsePrices(null)).isEmpty();
	}

	@Test
	@DisplayName("按公斤报价的日报不会把计数类食材的单位改成重量")
	void syncKeepsUnitFamilyIntact() {
		// 这是回归用例：日报只报元/公斤，若直接覆盖「鸡蛋 10个」的计价单位，
		// 单位族会从计数变成重量，模型写的「鸡蛋 3 个」就再也算不出钱。
		var bulletin = """
				猪肉平均价格为 22.30 元/公斤
				牛肉平均价格为 60.00 元/公斤
				鸡蛋平均价格为 11.10 元/公斤
				鲫鱼平均价格为 24.00 元/公斤
				""";

		for (var price : MoAWholesalePriceSync.parsePrices(bulletin)) {
			tools.publishOfficialPrice(price.name(), price.yuanPerKg(), "其他", LocalDate.of(2026, 11, 28));
		}

		var eggs = tools.lookup("鸡蛋");
		assertThat(eggs.unit()).isEqualTo("10个");
		assertThat(eggs.officialPricePerKg()).isEqualTo(11.10);
		// 关键断言：按个买鸡蛋必须还能算钱
		assertThat(IngredientPriceTools.costFromPrice(eggs, 3, "个")).isGreaterThan(0.0);

		// 按重量计价的食材则正常换成官方价
		assertThat(tools.lookup("牛肉").unitPrice()).isEqualTo(30.00);
		assertThat(tools.lookup("猪肉").unit()).isEqualTo("500g");
		assertThat(tools.lookup("鲫鱼").unit()).isEqualTo("500g");
	}

	@Test
	@DisplayName("格式异常的行计入失败数，不会静默丢掉")
	void countsUnreadableLines() {
		var outcome = MoAWholesalePriceSync.parseWithStats("""
				猪肉平均价格为 ... 元/公斤
				牛肉平均价格为 60.00 元/公斤
				""");

		assertThat(outcome.prices()).hasSize(1);
		assertThat(outcome.failed()).isEqualTo(1);
	}

	@Test
	@DisplayName("日报格式完全变化时解析为空且没有可读行")
	void reportsNothingWhenLayoutChanges() {
		var outcome = MoAWholesalePriceSync.parseWithStats("""
				<html><body><table><tr><td>品名</td><td>价格</td></tr></table></body></html>
				""");

		assertThat(outcome.prices()).isEmpty();
		assertThat(outcome.failed()).isZero();
	}

	@Test
	@DisplayName("尚未抓取过时状态为 unknown")
	void statusStartsUnknown() {
		var status = com.mealplanner.model.PriceSyncStatus.unknown();

		assertThat(status.healthy()).isFalse();
		assertThat(status.lastSuccessAt()).isNull();
		assertThat(status.parsedCount()).isZero();
	}
}
