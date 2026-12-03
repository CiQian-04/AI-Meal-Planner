package com.mealplanner.service;

import com.mealplanner.model.PriceSyncStatus;
import com.mealplanner.tool.IngredientPriceTools;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.security.KeyStore;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Imports the Ministry of Agriculture's publicly published daily wholesale price bulletin. */
@Component
@ConditionalOnProperty(name = "mealplanner.prices.moa-sync.enabled", havingValue = "true", matchIfMissing = true)
public class MoAWholesalePriceSync {

	private static final Logger log = LoggerFactory.getLogger(MoAWholesalePriceSync.class);
	private static final URI BULLETIN_INDEX = URI.create("https://scs.moa.gov.cn/jcyj/");
	private static final Pattern ARTICLE_PATH = Pattern.compile("/jcyj/\\d{6}/t\\d{8}_\\d+\\.htm");
	private static final Pattern PRICE = Pattern.compile(
			"(猪肉|牛肉|羊肉|鸡蛋|白条鸡|鲫鱼|鲤鱼|白鲢鱼|大带鱼)(?:平均价格为)?\\s*([\\d. ]+)\\s*元/公斤");
	private static final Pattern DATE = Pattern.compile("日期：\\s*(\\d{4}-\\d{2}-\\d{2})");
	private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");

	private final IngredientPriceTools priceTools;

	private final PriceSnapshotStore snapshotStore;

	private final HttpClient http = buildHttpClient();
	private volatile LocalDate lastUpdated;
	private volatile PriceSyncStatus status = PriceSyncStatus.unknown();

	public MoAWholesalePriceSync(IngredientPriceTools priceTools, PriceSnapshotStore snapshotStore) {
		this.priceTools = priceTools;
		this.snapshotStore = snapshotStore;
	}

	private static HttpClient buildHttpClient() {
		HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
		if (System.getProperty("os.name", "").toLowerCase().contains("windows")) {
			try {
				KeyStore roots = KeyStore.getInstance("Windows-ROOT");
				roots.load(null, null);
				TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
				trust.init(roots);
				SSLContext context = SSLContext.getInstance("TLS");
				context.init(null, trust.getTrustManagers(), null);
				builder.sslContext(context);
			}
			catch (Exception ex) {
				log.warn("Windows root certificate store unavailable; using the JVM default trust store: {}", ex.getMessage());
			}
		}
		return builder.build();
	}

	@EventListener(ApplicationReadyEvent.class)
	public void syncOnStartup() {
		syncDailyPrices();
	}

	@Scheduled(cron = "0 30 15 * * *", zone = "Asia/Shanghai")
	public void syncDailyPrices() {
		String attemptAt = OffsetDateTime.now().toString();
		try {
			String index = get(BULLETIN_INDEX);
			URI article = latestBulletin(index);
			if (article == null) {
				throw new IllegalStateException("农业农村部价格日报链接未找到");
			}
			String body = htmlText(get(article));
			Matcher dateMatch = DATE.matcher(body);
			if (!dateMatch.find()) {
				throw new IllegalStateException("价格日报中未找到发布日期");
			}
			LocalDate date = LocalDate.parse(dateMatch.group(1));
			if (date.equals(lastUpdated)) {
				return;
			}
			ParseOutcome outcome = parseWithStats(body);
			List<PublishedPrice> parsed = outcome.prices();
			if (parsed.isEmpty()) {
				throw new IllegalStateException("价格日报未解析到可用的单品价格");
			}
			List<String> updated = new ArrayList<>();
			for (PublishedPrice price : parsed) {
				// The bulletin quotes by kilogram; the price tool decides whether that can be
				// expressed in the pack the ingredient is sold in.
				priceTools.publishOfficialPrice(price.name(), price.yuanPerKg(), category(price.name()), date);
				updated.add(price.name());
			}
			lastUpdated = date;
			snapshotStore.save();
			status = new PriceSyncStatus(attemptAt, OffsetDateTime.now().toString(), date.toString(),
					parsed.size(), updated.size(), missingCategories(parsed), outcome.failed(), null, true);
			log.info("Imported {} Ministry of Agriculture wholesale prices for {} from {} ({} parsed, {} unreadable lines)",
					updated.size(), date, article, parsed.size(), outcome.failed());
		}
		catch (Exception ex) {
			// Keep the last known/sample prices when the public site is unavailable or changes format,
			// but remember that the refresh failed so the status endpoint can say so.
			status = new PriceSyncStatus(attemptAt, status.lastSuccessAt(), status.lastSuccessDate(),
					status.parsedCount(), status.updatedCount(), status.missingCategories(),
					status.parseErrors(), ex.getMessage(), false);
			log.warn("Could not refresh Ministry of Agriculture wholesale prices; keeping existing prices: {}", ex.getMessage());
		}
	}

	/** Health of the last import attempt, exposed by the status endpoint. */
	public PriceSyncStatus status() {
		return status;
	}

	/**
	 * One product price as published in the bulletin.
	 *
	 * @param name product name, e.g. "猪肉"
	 * @param yuanPerKg published price in CNY per kilogram
	 */
	public record PublishedPrice(String name, double yuanPerKg) {
	}

	/**
	 * The prices read from a bulletin, plus how many lines looked like a price but were unreadable.
	 *
	 * @param prices the readable prices
	 * @param failed lines that matched a product name but carried no usable number
	 */
	public record ParseOutcome(List<PublishedPrice> prices, int failed) {
	}

	/**
	 * Extract the single product prices from the text of a bulletin, counting the unreadable ones.
	 *
	 * <p>Separated from the download so the parsing can be tested without a network round trip.
	 * The failure count distinguishes a layout change from a quiet day: zero prices parsed with
	 * many failed lines means the page no longer looks like the parser expects.
	 *
	 * @param text the bulletin text
	 * @return the readable prices and the number of unreadable lines
	 */
	public static ParseOutcome parseWithStats(String text) {
		List<PublishedPrice> prices = new ArrayList<>();
		if (text == null || text.isBlank()) {
			return new ParseOutcome(prices, 0);
		}
		int failed = 0;
		Matcher matcher = PRICE.matcher(text);
		while (matcher.find()) {
			Matcher number = NUMBER.matcher(matcher.group(2));
			if (!number.find()) {
				failed++;
				continue;
			}
			double yuanPerKg;
			try {
				yuanPerKg = Double.parseDouble(matcher.group(2).replaceAll("\\s+", ""));
			}
			catch (NumberFormatException ex) {
				failed++;
				continue;
			}
			prices.add(new PublishedPrice(matcher.group(1), yuanPerKg));
		}
		return new ParseOutcome(prices, failed);
	}

	/**
	 * Extract the single product prices from the text of a bulletin.
	 *
	 * @param text the bulletin text
	 * @return every product the bulletin quotes by weight
	 */
	public static List<PublishedPrice> parsePrices(String text) {
		return parseWithStats(text).prices();
	}

	/** Categories the bulletin is expected to cover. */
	private static final List<String> EXPECTED_CATEGORIES = List.of("肉禽", "蛋豆", "水产");

	/**
	 * Categories the bulletin was expected to quote but did not.
	 *
	 * <p>A missing category usually means the parser stopped matching part of the page, which is
	 * worth surfacing even when the prices it did read are valid.
	 */
	private List<String> missingCategories(List<PublishedPrice> parsed) {
		Set<String> present = new LinkedHashSet<>();
		for (PublishedPrice price : parsed) {
			present.add(category(price.name()));
		}
		List<String> missing = new ArrayList<>();
		for (String expected : EXPECTED_CATEGORIES) {
			if (!present.contains(expected)) {
				missing.add(expected);
			}
		}
		return missing;
	}

	private String get(URI uri) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
				.header("User-Agent", "MealPlanner/1.0 (public daily price bulletin reader)")
				.header("Accept", "text/html,application/xhtml+xml").GET().build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new IllegalStateException("HTTP " + response.statusCode() + " from " + uri);
		}
		return response.body();
	}

	private URI latestBulletin(String html) throws Exception {
		final URI[] found = { null };
		final StringBuilder anchor = new StringBuilder();
		new ParserDelegator().parse(new StringReader(html), new HTMLEditorKit.ParserCallback() {
			private String href;
			@Override public void handleStartTag(HTML.Tag tag, MutableAttributeSet attrs, int pos) {
				if (tag == HTML.Tag.A) { href = (String) attrs.getAttribute(HTML.Attribute.HREF); anchor.setLength(0); }
			}
			@Override public void handleText(char[] data, int pos) {
				if (href != null) anchor.append(data);
			}
			@Override public void handleEndTag(HTML.Tag tag, int pos) {
				if (tag == HTML.Tag.A && href != null) {
					URI resolved = BULLETIN_INDEX.resolve(href);
					if (found[0] == null && anchor.toString().contains("农产品批发价格200指数")
							&& ARTICLE_PATH.matcher(resolved.getPath()).find()) {
						found[0] = resolved;
					}
					href = null;
				}
			}
		}, true);
		return found[0];
	}

	private String htmlText(String html) throws Exception {
		StringBuilder text = new StringBuilder();
		new ParserDelegator().parse(new StringReader(html), new HTMLEditorKit.ParserCallback() {
			@Override public void handleText(char[] data, int pos) { text.append(data).append(' '); }
		}, true);
		return text.toString();
	}

	private String category(String name) {
		return switch (name) {
			case "猪肉", "牛肉", "羊肉", "白条鸡" -> "肉禽";
			case "鸡蛋" -> "蛋豆";
			default -> "水产";
		};
	}
}
