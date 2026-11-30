package com.mealplanner.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mealplanner.model.IngredientPrice;
import com.mealplanner.tool.IngredientPriceTools;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps the prices published by the Ministry of Agriculture across restarts.
 *
 * <p>The bundled {@code data/prices.json} stays the editable source of the sample prices. This
 * store only snapshots the entries whose prices came from the official bulletin - including the
 * ingredients the bulletin adds that the sample database does not carry - and writes them back to
 * an overlay file on disk. Nothing is written into the jar or into the source tree.
 *
 * <p>Deleting the snapshot file restores the bundled sample prices on the next start.
 */
@Component
public class PriceSnapshotStore {

	private static final Logger log = LoggerFactory.getLogger(PriceSnapshotStore.class);

	private final IngredientPriceTools priceTools;

	private final ObjectMapper objectMapper;

	private final Path path;

	public PriceSnapshotStore(IngredientPriceTools priceTools, ObjectMapper objectMapper,
			@Value("${mealplanner.prices.snapshot-path:data/price-snapshot.json}") String snapshotPath) {
		this.priceTools = priceTools;
		this.objectMapper = objectMapper;
		// An empty path disables persistence without removing the bean: a conditional bean would
		// break the price sync, which depends on it.
		this.path = snapshotPath == null || snapshotPath.isBlank() ? null : Path.of(snapshotPath);
		load();
	}

	/**
	 * Restore the official prices from the snapshot, if there is one.
	 *
	 * <p>Failures are logged and ignored: a missing or damaged snapshot must never stop the app.
	 */
	public void load() {
		if (path == null || !Files.isRegularFile(path)) {
			return;
		}
		try {
			Map<String, List<IngredientPrice>> snapshot = objectMapper.readValue(
					Files.readAllBytes(path), new TypeReference<>() {
					});
			List<IngredientPrice> entries = snapshot == null ? null : snapshot.get("prices");
			if (entries == null || entries.isEmpty()) {
				return;
			}
			priceTools.restoreSnapshot(entries);
			log.info("Restored {} official prices from {}", entries.size(), path);
		}
		catch (Exception ex) {
			log.warn("Could not read price snapshot {}; using the bundled prices instead: {}", path, ex.getMessage());
		}
	}

	/**
	 * Write the current official prices to disk.
	 *
	 * <p>The file is written to a temporary sibling and then moved into place, so a crash while
	 * writing cannot leave a half-written snapshot behind. A failure to write never breaks the
	 * planning request that triggered the sync.
	 */
	public void save() {
		if (path == null) {
			return;
		}
		List<IngredientPrice> entries = priceTools.officialEntries();
		if (entries.isEmpty()) {
			return;
		}
		Path parent = path.toAbsolutePath().getParent();
		Path temporary = null;
		try {
			if (parent != null) {
				Files.createDirectories(parent);
			}
			temporary = Files.createTempFile(parent == null ? Path.of(".") : parent,
					"price-snapshot-", ".tmp");
			objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(),
					Map.of("prices", entries));
			try {
				Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.ATOMIC_MOVE);
			}
			catch (IOException ex) {
				Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
			}
			log.info("Saved {} official prices to {}", entries.size(), path);
		}
		catch (IOException ex) {
			log.warn("Could not save price snapshot {}; prices stay in memory for this run: {}",
					path, ex.getMessage());
		}
		finally {
			if (temporary != null) {
				try {
					Files.deleteIfExists(temporary);
				}
				catch (IOException ignored) {
					// The temporary file is best effort only.
				}
			}
		}
	}

	/** The file the snapshot is written to, exposed for tests and diagnostics. */
	public Path path() {
		return path;
	}
}
