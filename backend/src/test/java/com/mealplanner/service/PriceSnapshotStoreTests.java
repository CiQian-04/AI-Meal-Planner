package com.mealplanner.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.IngredientPrice;
import com.mealplanner.tool.IngredientPriceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for the on-disk snapshot of official prices.
 */
class PriceSnapshotStoreTests {

	private final ObjectMapper objectMapper = new ObjectMapper();

	@TempDir
	Path tempDir;

	private PriceSnapshotStore store(Path path, IngredientPriceTools tools) {
		return new PriceSnapshotStore(tools, objectMapper, path.toString());
	}

	@Test
	@DisplayName("同步后的官方价写入快照，新实例加载后仍然有效")
	void officialPricesSurviveARestart() throws Exception {
		Path path = tempDir.resolve("prices.json");
		IngredientPriceTools first = new IngredientPriceTools(objectMapper);
		PriceSnapshotStore firstStore = store(path, first);

		first.publishOfficialPrice("牛肉", 60.00, "肉禽", LocalDate.of(2026, 11, 28));
		first.publishOfficialPrice("鸡蛋", 11.10, "蛋豆", LocalDate.of(2026, 11, 28));
		first.publishOfficialPrice("鲫鱼", 24.00, "水产", LocalDate.of(2026, 11, 28));
		firstStore.save();

		assertThat(Files.isRegularFile(path)).isTrue();

		// 模拟重启：全新的价格库与快照存储
		IngredientPriceTools second = new IngredientPriceTools(objectMapper);
		store(path, second);

		assertThat(second.lookup("牛肉").unitPrice()).isEqualTo(30.00);
		assertThat(second.lookup("牛肉").source()).isEqualTo(IngredientPriceTools.OFFICIAL_SOURCE);
		// 鸡蛋按个计价，官方价只作为参考存下来
		assertThat(second.lookup("鸡蛋").unit()).isEqualTo("10个");
		assertThat(second.lookup("鸡蛋").officialPricePerKg()).isEqualTo(11.10);
		// 官方日报新增的食材也留了下来
		assertThat(second.lookup("鲫鱼").unitPrice()).isEqualTo(12.00);
	}

	@Test
	@DisplayName("快照只保存官方价条目，不保存全部示例价")
	void snapshotContainsOnlyOfficialEntries() throws Exception {
		Path path = tempDir.resolve("prices.json");
		IngredientPriceTools tools = new IngredientPriceTools(objectMapper);
		PriceSnapshotStore snapshot = store(path, tools);

		tools.publishOfficialPrice("牛肉", 60.00, "肉禽", LocalDate.of(2026, 11, 28));
		snapshot.save();

		String content = Files.readString(path);
		assertThat(content).contains("牛肉").doesNotContain("上海青");
	}

	@Test
	@DisplayName("快照文件不存在时正常启动")
	void missingSnapshotIsFine() {
		IngredientPriceTools tools = new IngredientPriceTools(objectMapper);
		PriceSnapshotStore snapshot = store(tempDir.resolve("does-not-exist.json"), tools);

		assertThat(Files.exists(snapshot.path())).isFalse();
		assertThat(tools.lookup("牛肉").unitPrice()).isEqualTo(35.00);
	}

	@Test
	@DisplayName("损坏的快照被忽略，不阻断启动")
	void brokenSnapshotIsIgnored() throws Exception {
		Path path = tempDir.resolve("prices.json");
		Files.writeString(path, "this is not json");
		IngredientPriceTools tools = new IngredientPriceTools(objectMapper);

		store(path, tools);

		assertThat(tools.lookup("牛肉").unitPrice()).isEqualTo(35.00);
	}

	@Test
	@DisplayName("空路径关闭持久化")
	void blankPathDisablesPersistence() throws Exception {
		IngredientPriceTools tools = new IngredientPriceTools(objectMapper);

		PriceSnapshotStore snapshot = new PriceSnapshotStore(tools, objectMapper, "  ");
		tools.publishOfficialPrice("牛肉", 60.00, "肉禽", LocalDate.of(2026, 11, 28));
		snapshot.save();

		assertThat(snapshot.path()).isNull();
		assertThat(tools.lookup("牛肉").unitPrice()).isEqualTo(30.00);
	}

	@Test
	@DisplayName("恢复快照时跳过无效条目")
	void restoreSkipsInvalidEntries() {
		IngredientPriceTools tools = new IngredientPriceTools(objectMapper);
		double before = tools.lookup("牛肉").unitPrice();

		tools.restoreSnapshot(java.util.Arrays.asList(
				null,
				new IngredientPrice(false, "未知", "", 0, "未知", java.util.List.of(), "", null, null, null),
				new IngredientPrice(true, "牛肉", "500g", 30.00, "肉禽", java.util.List.of(),
						IngredientPriceTools.OFFICIAL_SOURCE, "2026-11-28", 60.00, "2026-11-28")));

		assertThat(tools.lookup("牛肉").unitPrice()).isEqualTo(30.00);
		assertThat(before).isEqualTo(35.00);
	}
}
