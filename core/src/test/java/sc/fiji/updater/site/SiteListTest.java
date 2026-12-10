/*
 * #%L
 * Fiji software for multidimensional image processing and analysis.
 * %%
 * Copyright (C) 2009 - 2026 Fiji developers.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */


package sc.fiji.updater.site;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;
import org.scijava.log.LogLevel;
import org.scijava.log.LogListener;
import org.scijava.log.LogMessage;
import org.scijava.log.LogSource;
import org.scijava.log.Logger;

import sc.fiji.updater.UpdateSite;

/**
 * Tests {@link SiteList}.
 * <p>
 * The fixture is a copy of the real {@code sites.yml}, refreshed now and
 * then. What the reader accepts is only correct relative to what that file
 * actually contains, so the fixture is the test that matters most here.
 * </p>
 * <p>
 * Both it and {@code shape-cases.txt} are copies; the originals live in the
 * imagej/list-of-update-sites repository, whose validator runs the same
 * cases.
 * </p>
 */
public class SiteListTest {

	private static final String A = "  - name: \"A\"\n" +
		"    url: \"https://a.example/\"\n";

	private static final String B = "  - name: \"B\"\n" +
		"    url: \"https://b.example/\"\n";

	@Test
	public void testRealSiteList() throws IOException {
		final String text = fixture();
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse(text, log);

		// Every entry made it, and nothing needed saying about any of them.
		final int entries = text.split("\n  - name: ", -1).length - 1;
		assertTrue(entries > 300);
		assertEquals(entries, sites.size());
		assertEquals(new ArrayList<>(), log.messages);

		final Map<String, UpdateSite> byName = new HashMap<>();
		for (final UpdateSite site : sites) {
			assertTrue(site.isOfficial());
			assertTrue(site.getURL().startsWith("http"));
			byName.put(site.getName(), site);
		}
		assertEquals(entries, byName.size());

		final UpdateSite imagej = sites.get(0);
		assertEquals("ImageJ", imagej.getName());
		assertEquals("https://update.imagej.net/", imagej.getURL());
		assertTrue(imagej.isObsolete());
		assertEquals("Base update site for Fiji-Stable (along with Fiji and " +
			"Java-8). No need to add this to your list of update sites; it is " +
			"already included with Fiji-Stable.", imagej.getDescription());
		assertEquals("ImageJ2 developers", imagej.getMaintainer());

		assertTrue(byName.get("Java-8").isObsolete());
		assertFalse(byName.get("Fiji-Latest").isObsolete());
		assertFalse(byName.get("Fiji-Hotfixes").isObsolete());

		// Several maintainers, Markdown links reduced to their text.
		assertEquals("Uwe Schmidt, Martin Weigert",
			byName.get("StarDist").getMaintainer());

		// More-indented lines, which YAML keeps line breaks around.
		assertEquals("SIMcheck: a package of ImageJ tools for assessing the " +
			"quality and reliability of Structured Illumination Microscopy (SIM) " +
			"data.", byName.get("SIMcheck").getDescription());

		// Inline HTML and strong emphasis.
		final String fracLac = byName.get("FracLac Suite").getDescription();
		assertTrue(fracLac, fracLac.startsWith("Fractal Analysis and Modelling " +
			"tools for neuroscience and other disciplines. Analysis: DB, " +
			"lacunarity, multifractal spectra,"));
		assertTrue(fracLac, fracLac.contains("settings (*.fl) files."));
	}

	@Test
	public void testFolding() throws IOException {
		final UpdateSite site = parseOne(
			"    description: >-\n" +
			"      one\n" +
			"      two\n" +
			"\n" +
			"\n" +
			"      three\n" +
			"        indented\n" +
			"      four\n");
		// Note: one blank line folds to a line break, which Markdown reads as
		// the same paragraph; two make a paragraph break. Plain text joins the
		// lines of a paragraph, so only the paragraph break survives.
		assertEquals("one two\nthree indented four", site.getDescription());
	}

	/** Valid YAML the list does not use today, but might. */
	@Test
	public void testBlankLinesAndCommentsBetweenKeys() throws IOException {
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("# The list.\n" +
			"sites: # all of them\n" +
			"  - name: \"A\"\n" +
			"\n" +
			"    # The URL.\n" +
			"    url: \"https://a.example/\"\n" +
			"    obsolete: true\n" +
			"\n" + B, log);
		assertEquals(2, sites.size());
		assertEquals("https://a.example/", sites.get(0).getURL());
		assertTrue(sites.get(0).isObsolete());
		assertEquals(new ArrayList<>(), log.messages);
	}

	@Test
	public void testUnknownKeysAreInformation() throws IOException {
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("version: 2\n" +
			"sites:\n" + A +
			"    future: \"scalar\"\n" +
			"    nested:\n" +
			"      - \"x\"\n" +
			"\n" +
			"      - \"y\"\n" +
			"    description: >-\n" +
			"      A site.\n" +
			"\n" + B +
			"    future: \"again\"\n" +
			"extra:\n" +
			"  more: \"stuff\"\n", log);
		assertEquals(2, sites.size());
		assertEquals("A site.", sites.get(0).getDescription());
		assertEquals("B", sites.get(1).getName());
		assertFalse(sites.get(1).isObsolete());
		assertNull(sites.get(1).getDescription());
		assertNull(sites.get(1).getMaintainer());
		// Once per key, however often it appears.
		assertEquals(4, log.messages.size());
		for (final String message : log.messages) {
			assertTrue(message, message.startsWith("INFO "));
		}
		assertTrue(log.messages.get(1), log.messages.get(1).contains("line 5"));
	}

	@Test
	public void testBrokenEntriesAreSkippedWithAWarning() throws IOException {
		assertSkipsA("  - name: A\n    url: \"https://a.example/\"\n");
		assertSkipsA("  - name: 'A'\n    url: \"https://a.example/\"\n");
		assertSkipsA("  - name: \"A\"\n    url: \"https://a.example/\\x\"\n");
		assertSkipsA("  - name: \"A\"\n");
		assertSkipsA("  - url: \"https://a.example/\"\n");
		assertSkipsA(A + "    url: \"https://b.example/\"\n");
		assertSkipsA("  - name: \"A\"\n     url: \"https://a.example/\"\n");
		assertSkipsA("  - name: \"A\"\n\turl: \"https://a.example/\"\n");
		assertSkipsA("  - just a string\n");
		// Lines belonging to no site cost nothing else.
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("sites:\n" +
			"    stray: \"line\"\n" + B, log);
		assertEquals(1, sites.size());
		assertEquals(1, log.messages.size());
		assertTrue(log.messages.get(0).startsWith("WARNING "));
	}

	@Test
	public void testMalformedOptionalValuesAreIgnoredWithAWarning()
		throws IOException
	{
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("sites:\n" + A +
			"    obsolete: yes\n" +
			"    description: |\n" +
			"      literal\n" +
			"    maintainers:\n" +
			"      - \"Somebody\"\n" +
			"      - Nobody\n" + B, log);
		assertEquals(2, sites.size());
		final UpdateSite a = sites.get(0);
		assertFalse(a.isObsolete());
		assertNull(a.getDescription());
		assertEquals("Somebody", a.getMaintainer());
		assertEquals(3, log.messages.size());
		for (final String message : log.messages) {
			assertTrue(message, message.startsWith("WARNING "));
		}
	}

	@Test
	public void testUnreadableListsAreErrors() {
		assertRefused("");
		assertRefused("nothing: here\n");
		assertRefused("sites:\n");
		assertRefused("sites: \"inline\"\n" + A);
		assertRefused("sites:\n" + A + "sites:\n" + B);
		// Every entry broken: nothing listed at all.
		assertRefused("sites:\n  - name: A\n");
		// What a captive portal or a proxy serves instead.
		assertRefused("<!DOCTYPE html>\n<html><body>Please log in.</body></html>\n");
		assertRefused("  sites:\n" + A);
	}

	/**
	 * Runs the shape cases shared with the list's own validator. Each records
	 * what the updater does with a small sites.yml and whether the validator
	 * passes it; the validator runs the same file in its own repository.
	 */
	@Test
	public void testSharedShapeCases() throws IOException {
		final Pattern header = Pattern.compile("### updater=(silent|info|warn|error)" +
			"(?: sites=(\\d+))? validator=(pass|fail): (.+)");
		final List<String> failures = new ArrayList<>();
		int count = 0;
		for (final String chunk : resource("shape-cases.txt").split("\n(?=### )")) {
			if (!chunk.startsWith("### ")) continue; // the preamble
			count++;
			final int eol = chunk.indexOf('\n');
			final Matcher m = header.matcher(chunk.substring(0, eol));
			assertTrue("Malformed case header: " + chunk.substring(0, eol), m.matches());
			final String expected = m.group(1);
			final String title = m.group(4);
			if (m.group(3).equals("pass") && !expected.equals("silent")) {
				failures.add(title + ": the validator may pass only what the " +
					"updater reads silently");
			}
			final Log log = new Log();
			String actual;
			List<UpdateSite> sites = null;
			try {
				sites = SiteList.parse(chunk.substring(eol + 1), log);
				actual = log.messages.stream().anyMatch(s -> s.startsWith("WARNING ")) ? "warn"
					: log.messages.isEmpty() ? "silent" : "info";
			}
			catch (final IOException e) {
				actual = "error";
			}
			if (!actual.equals(expected)) {
				failures.add(title + ": expected " + expected + ", was " + actual +
					" " + log.messages);
			}
			else if (m.group(2) != null &&
				sites.size() != Integer.parseInt(m.group(2)))
			{
				failures.add(title + ": expected " + m.group(2) + " sites, read " +
					sites.size());
			}
		}
		assertTrue(count > 10);
		assertEquals(new ArrayList<>(), failures);
	}

	@Test
	public void testStripComment() {
		assertEquals("\"A\"", SiteList.stripComment("\"A\" # the name"));
		assertEquals("\"A # B\"", SiteList.stripComment("\"A # B\""));
		assertEquals("\"A \\\" # B\"", SiteList.stripComment("\"A \\\" # B\" # c"));
		assertEquals("\"A\" junk # c", SiteList.stripComment("\"A\" junk # c"));
		assertEquals("true", SiteList.stripComment("true # still maintained"));
		assertEquals(">-", SiteList.stripComment(">- # what it is"));
		assertEquals("", SiteList.stripComment("# only a comment"));
		assertEquals("https://a.example/#anchor",
			SiteList.stripComment("https://a.example/#anchor"));
	}

	@Test
	public void testPlainText() {
		assertEquals("see docs and code",
			SiteList.plainText("see [docs](https://x/y_(z)) and `code`"));
		assertEquals("bold, bold, em, em, and *.lsm files",
			SiteList.plainText("**bold**, __bold__, *em*, _em_, and *.lsm files"));
		assertEquals("snake_case_name stays",
			SiteList.plainText("snake_case_name stays"));
		assertEquals("https://x.example/ & <tags>",
			SiteList.plainText("<https://x.example/> &amp; &lt;tags&gt;"));
	}

	private static UpdateSite parseOne(final String keys) throws IOException {
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("sites:\n" + A + keys, log);
		assertEquals(1, sites.size());
		assertEquals(new ArrayList<>(), log.messages);
		return sites.get(0);
	}

	/** Asserts the given entry is skipped with a warning, and B is still read. */
	private static void assertSkipsA(final String entry) throws IOException {
		final Log log = new Log();
		final List<UpdateSite> sites = SiteList.parse("sites:\n" + entry + B, log);
		assertEquals(entry, 1, sites.size());
		assertEquals(entry, "B", sites.get(0).getName());
		assertEquals(entry, 1, log.messages.size());
		assertTrue(log.messages.get(0), log.messages.get(0).startsWith("WARNING "));
	}

	private static void assertRefused(final String text) {
		try {
			SiteList.parse(text, new Log());
			fail("Accepted:\n" + text);
		}
		catch (final IOException e) {
			// expected
		}
	}

	private static String fixture() throws IOException {
		return resource("sites.yml");
	}

	private static String resource(final String name) throws IOException {
		try (final InputStream in = SiteListTest.class.getResourceAsStream(name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** Records what is logged, as "LEVEL message". */
	private static class Log implements Logger {

		final List<String> messages = new ArrayList<>();

		@Override
		public void alwaysLog(final int level, final Object msg,
			final Throwable t)
		{
			messages.add(LogLevel.prefix(level) + " " + msg);
		}

		@Override
		public LogSource getSource() {
			return LogSource.newRoot();
		}

		@Override
		public int getLevel() {
			return LogLevel.TRACE;
		}

		@Override
		public Logger subLogger(final String name, final int level) {
			return this;
		}

		@Override
		public void addLogListener(final LogListener listener) {}

		@Override
		public void removeLogListener(final LogListener listener) {}

		@Override
		public void notifyListeners(final LogMessage message) {}
	}
}
