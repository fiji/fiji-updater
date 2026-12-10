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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import sc.fiji.updater.UpdateSite;

/**
 * Tests {@link SiteList}.
 * <p>
 * The fixture is a copy of the real {@code sites.yml}, refreshed now and
 * then. What the reader accepts is only correct relative to what that file
 * actually contains, so the fixture is the test that matters most here.
 * </p>
 */
public class SiteListTest {

	@Test
	public void testRealSiteList() throws IOException {
		final String text = fixture();
		final List<UpdateSite> sites = SiteList.parse(text);

		// Every entry made it: none were skipped.
		final int entries = text.split("\n  - name: ", -1).length - 1;
		assertTrue(entries > 300);
		assertEquals(entries, sites.size());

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

	@Test
	public void testUnknownKeysArePassedOver() throws IOException {
		final List<UpdateSite> sites = SiteList.parse("sites:\n" +
			"  - name: \"A\"\n" +
			"    url: \"https://a.example/\"\n" +
			"    future: \"scalar\"\n" +
			"    nested:\n" +
			"      - \"x\"\n" +
			"\n" +
			"      - \"y\"\n" +
			"    description: >-\n" +
			"      A site.\n" +
			"\n" +
			"  - name: \"B\"\n" +
			"    url: \"https://b.example/\"\n");
		assertEquals(2, sites.size());
		assertEquals("A site.", sites.get(0).getDescription());
		assertEquals("B", sites.get(1).getName());
		assertFalse(sites.get(1).isObsolete());
		assertNull(sites.get(1).getDescription());
		assertNull(sites.get(1).getMaintainer());
	}

	@Test
	public void testStrayShapesAreRefused() {
		final String entry = "sites:\n  - name: \"A\"\n";
		assertRefused("nothing: here\n");
		assertRefused("sites:\n");
		// Unquoted, single-quoted, and badly escaped values.
		assertRefused("sites:\n  - name: A\n    url: \"https://a.example/\"\n");
		assertRefused("sites:\n  - name: 'A'\n    url: \"https://a.example/\"\n");
		assertRefused(entry + "    url: \"https://a.example/\\x\"\n");
		// No URL; a duplicated one.
		assertRefused(entry);
		assertRefused(entry + "    url: \"https://a.example/\"\n" +
			"    url: \"https://b.example/\"\n");
		// Anything but true or false.
		assertRefused(entry + "    url: \"https://a.example/\"\n" +
			"    obsolete: yes\n");
		// Misindented keys and entries, and tabs.
		assertRefused(entry + "     url: \"https://a.example/\"\n");
		assertRefused(entry + "\turl: \"https://a.example/\"\n");
		assertRefused(entry + "    url: \"https://a.example/\"\n" +
			"   - name: \"B\"\n    url: \"https://b.example/\"\n");
		// A blank line in the middle of an entry would leave its remainder
		// attached to nothing.
		assertRefused(entry + "\n    url: \"https://a.example/\"\n");
		// A block scalar of a kind not used.
		assertRefused(entry + "    url: \"https://a.example/\"\n" +
			"    description: |\n      text\n");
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
		final List<UpdateSite> sites = SiteList.parse("sites:\n" +
			"  - name: \"A\"\n" +
			"    url: \"https://a.example/\"\n" + keys);
		assertEquals(1, sites.size());
		return sites.get(0);
	}

	private static void assertRefused(final String text) {
		try {
			SiteList.parse(text);
			fail("Accepted:\n" + text);
		}
		catch (final IOException e) {
			// expected
		}
	}

	private static String fixture() throws IOException {
		try (final InputStream in =
			SiteListTest.class.getResourceAsStream("sites.yml"))
		{
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
