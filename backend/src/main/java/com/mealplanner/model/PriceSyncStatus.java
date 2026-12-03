package com.mealplanner.model;

import java.util.List;

/**
 * Health of the official wholesale price import.
 *
 * <p>The import scrapes a public bulletin whose layout can change without notice. When it breaks
 * the application keeps serving the last known prices, which means a silent failure looks exactly
 * like a healthy one. This status makes the difference visible: when the last attempt failed, the
 * last success date and the error are both reported.
 *
 * @param lastAttemptAt when the last import attempt started, ISO-8601
 * @param lastSuccessAt when an import last completed successfully, ISO-8601
 * @param lastSuccessDate publication date of the bulletin used by the last successful import
 * @param parsedCount single-product prices parsed by the last successful import
 * @param updatedCount prices actually written by the last successful import
 * @param missingCategories categories the bulletin was expected to cover but did not
 * @param parseErrors prices that matched the shape of a line but could not be read
 * @param lastError why the last attempt failed, {@code null} when it succeeded
 * @param healthy whether the last attempt succeeded
 */
public record PriceSyncStatus(
		String lastAttemptAt,
		String lastSuccessAt,
		String lastSuccessDate,
		int parsedCount,
		int updatedCount,
		List<String> missingCategories,
		int parseErrors,
		String lastError,
		boolean healthy) {

	/** The status before any import has run. */
	public static PriceSyncStatus unknown() {
		return new PriceSyncStatus(null, null, null, 0, 0, List.of(), 0, null, false);
	}
}
