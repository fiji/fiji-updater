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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import sc.fiji.updater.UpdateSite;

/**
 * Reads the published list of update sites, {@code sites.yml}.
 * <p>
 * This is not a YAML parser, and deliberately so. The file's shape is fixed
 * by the repository that publishes it, so what is read here is exactly that
 * shape and nothing more, which keeps a YAML library out of the updater's
 * dependencies:
 * </p>
 *
 * <pre>
 * sites:
 *   - name: "Some Site"
 *     id: "SomeSite"
 *     url: "https://sites.imagej.net/SomeSite/"
 *     obsolete: true
 *     description: &gt;-
 *       Folded Markdown, over
 *       as many lines as it likes.
 *     maintainers:
 *       - "[Somebody](https://imagej.net/people/somebody)"
 * </pre>
 * <p>
 * Anything outside that shape is an error rather than something to skip. A
 * line skipped could be a site skipped, and a site missing from the list is
 * one that has vanished as far as every client is concerned. The exception
 * is a key this reader does not know: its value, and any lines indented
 * beneath it, are passed over. That is what lets the list grow a field --
 * as {@code obsolete} was grown -- without every updater already deployed
 * refusing the whole list over it.
 * </p>
 */
final class SiteList {

	private SiteList() {
		// NB: prevent instantiation of utility class
	}

	/** Indentation of each entry's dash. */
	private static final int ENTRY_INDENT = 2;

	/** Indentation of each entry's keys. */
	private static final int KEY_INDENT = 4;

	private static final Pattern KEY_VALUE =
		Pattern.compile("([A-Za-z][A-Za-z0-9_-]*):(?: (.*))?");

	/**
	 * Parses the given {@code sites.yml} content.
	 *
	 * @param text the whole file.
	 * @return the sites listed, in the order listed, each marked official.
	 * @throws IOException if the content strays from the expected shape.
	 */
	static List<UpdateSite> parse(final String text) throws IOException {
		final String[] lines = text.split("\r?\n", -1);
		final List<UpdateSite> sites = new ArrayList<>();
		int i = skipBlank(lines, 0);
		if (i >= lines.length || !lines[i].equals("sites:")) {
			throw error(i, "expected 'sites:'");
		}
		i = skipBlank(lines, i + 1);
		while (i < lines.length) {
			i = parseEntry(lines, i, sites);
			i = skipBlank(lines, i);
		}
		if (sites.isEmpty()) throw new IOException("sites.yml lists no sites");
		return sites;
	}

	/** Parses one entry starting at line {@code i}; returns the line after it. */
	private static int parseEntry(final String[] lines, int i,
		final List<UpdateSite> sites) throws IOException
	{
		final int start = i;
		if (indent(lines[i]) != ENTRY_INDENT || !lines[i].startsWith("- ",
			ENTRY_INDENT))
		{
			throw error(i, "expected a new entry ('  - name: ...')");
		}
		String name = null, url = null, description = null;
		Boolean obsolete = null;
		final List<String> maintainers = new ArrayList<>();
		// Note: the first key shares the dash's line; treat it as if it were
		// indented like the rest.
		String line = repeat(' ', KEY_INDENT) + lines[i].substring(ENTRY_INDENT + 2);
		while (true) {
			if (indent(line) != KEY_INDENT) throw error(i, "expected a key");
			final Matcher m = KEY_VALUE.matcher(line.substring(KEY_INDENT));
			if (!m.matches()) throw error(i, "expected 'key: value'");
			final String key = m.group(1);
			final String value = m.group(2);
			i++;
			switch (key) {
				case "name":
					name = once(name, key, quoted(value, i - 1), i - 1);
					break;
				case "url":
					url = once(url, key, quoted(value, i - 1), i - 1);
					break;
				case "id":
					// Note: required by the list's own validation, and not yet
					// used here; see "Update site identity" in REMAINING-WORK.md.
					quoted(value, i - 1);
					break;
				case "obsolete":
					if (obsolete != null) throw error(i - 1, "duplicate 'obsolete'");
					if ("true".equals(value)) obsolete = true;
					else if ("false".equals(value)) obsolete = false;
					else throw error(i - 1, "expected 'true' or 'false'");
					break;
				case "description": {
					if (description != null) throw error(i - 1, "duplicate 'description'");
					final StringBuilder folded = new StringBuilder();
					if (">-".equals(value)) i = folded(lines, i, folded);
					else folded.append(quoted(value, i - 1));
					description = folded.toString();
					break;
				}
				case "maintainers":
					if (!maintainers.isEmpty()) throw error(i - 1, "duplicate 'maintainers'");
					if (value != null) throw error(i - 1, "expected a list on the following lines");
					while (i < lines.length && indent(lines[i]) == KEY_INDENT + 2 &&
						lines[i].startsWith("- ", KEY_INDENT + 2))
					{
						maintainers.add(quoted(lines[i].substring(KEY_INDENT + 4), i));
						i++;
					}
					if (maintainers.isEmpty()) throw error(i, "expected '- \"maintainer\"'");
					break;
				default:
					// A key from the future: pass over it and anything nested under
					// it, blank lines included where more nested lines follow them.
					while (true) {
						int next = i;
						while (next < lines.length && isBlank(lines[next])) next++;
						if (next >= lines.length || indent(lines[next]) <= KEY_INDENT) break;
						i = next + 1;
					}
			}
			if (i >= lines.length || isBlank(lines[i]) ||
				indent(lines[i]) <= ENTRY_INDENT) break;
			line = lines[i];
		}
		if (name == null || name.isEmpty()) throw error(start, "entry has no name");
		if (url == null || url.isEmpty()) throw error(start, "entry has no url");

		final UpdateSite site = new UpdateSite(name, url, null, null,
			description == null ? null : plainText(description),
			maintainers.isEmpty() ? null : plainText(String.join(", ", maintainers)),
			0L);
		site.setOfficial(true);
		site.setObsolete(obsolete != null && obsolete);
		sites.add(site);
		return i;
	}

	/**
	 * Reads a folded block scalar ({@code >-}) starting at line {@code i} into
	 * {@code out}; returns the line after it.
	 * <p>
	 * Folding follows YAML: a single line break between two lines at the
	 * block's indentation becomes a space; an empty line becomes a line break;
	 * a line indented further keeps its line breaks and its extra indentation.
	 * Trailing line breaks are stripped, which is what the {@code -} asks for.
	 * </p>
	 */
	private static int folded(final String[] lines, int i, final StringBuilder out)
		throws IOException
	{
		int blockIndent = -1;
		int empties = 0;
		boolean first = true, previousMoreIndented = false;
		for (; i < lines.length; i++) {
			final String line = lines[i];
			if (isBlank(line)) {
				empties++;
				continue;
			}
			final int indent = indent(line);
			if (blockIndent < 0) {
				if (indent <= KEY_INDENT) throw error(i, "expected an indented description");
				blockIndent = indent;
			}
			if (indent < blockIndent) break;
			final String content = line.substring(blockIndent);
			final boolean moreIndented = indent > blockIndent;
			if (first) {
				repeat(out, '\n', empties);
				first = false;
			}
			else if (moreIndented || previousMoreIndented) {
				repeat(out, '\n', empties + 1);
			}
			else if (empties > 0) {
				repeat(out, '\n', empties);
			}
			else out.append(' ');
			out.append(content);
			empties = 0;
			previousMoreIndented = moreIndented;
		}
		if (first) throw error(i, "empty description");
		// Note: blank lines after the block belong to whatever follows it.
		return i - empties;
	}

	/**
	 * Reads a double-quoted scalar, which is the only kind of single-line
	 * value the list uses.
	 */
	private static String quoted(final String value, final int line)
		throws IOException
	{
		if (value == null || value.length() < 2 || !value.startsWith("\"") ||
			!value.endsWith("\""))
		{
			throw error(line, "expected a double-quoted string");
		}
		final StringBuilder sb = new StringBuilder();
		for (int j = 1; j < value.length() - 1; j++) {
			final char c = value.charAt(j);
			if (c == '"') throw error(line, "unescaped quote");
			if (c != '\\') {
				sb.append(c);
				continue;
			}
			if (++j >= value.length() - 1) throw error(line, "dangling backslash");
			final char e = value.charAt(j);
			switch (e) {
				case '"': case '\\': case '/': sb.append(e); break;
				case 'n': sb.append('\n'); break;
				case 't': sb.append('\t'); break;
				default: throw error(line, "unsupported escape '\\" + e + "'");
			}
		}
		return sb.toString();
	}

	/**
	 * Reduces the Markdown the list is written in to the plain text the
	 * updater has always displayed.
	 * <p>
	 * This mirrors what the list's own generator did on its way to the page
	 * the updater used to read: render the Markdown, then keep only the text.
	 * Link targets are dropped and link text kept, emphasis and code markers
	 * go, inline HTML tags are removed, and each paragraph becomes one line.
	 * </p>
	 */
	static String plainText(final String markdown) {
		String s = markdown;
		// Autolinks, before tag stripping takes them for tags.
		s = s.replaceAll("<(https?://[^>\\s]+)>", "$1");
		// Images and links: keep the text. A target may itself contain one
		// level of parentheses, as Wikipedia links do.
		s = s.replaceAll("!?\\[([^\\]]*)\\]\\((?:[^()]|\\([^()]*\\))*\\)", "$1");
		s = s.replaceAll("<[^>]*>", "");
		s = s.replaceAll("`([^`]*)`", "$1");
		s = s.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
		s = s.replaceAll("__(.+?)__", "$1");
		s = s.replaceAll("(?<![\\w*])\\*(?=\\S)(.+?)(?<=\\S)\\*(?![\\w*])", "$1");
		s = s.replaceAll("(?<!\\w)_(?=\\S)(.+?)(?<=\\S)_(?!\\w)", "$1");
		s = s.replaceAll("\\\\(\\p{Punct})", "$1");
		s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
			.replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&");
		final StringBuilder out = new StringBuilder();
		for (final String paragraph : s.split("\\n\\s*\\n")) {
			final String p = paragraph.trim().replaceAll("\\s+", " ");
			if (p.isEmpty()) continue;
			if (out.length() > 0) out.append('\n');
			out.append(p);
		}
		return out.toString();
	}

	private static String once(final String previous, final String key,
		final String value, final int line) throws IOException
	{
		if (previous != null) throw error(line, "duplicate '" + key + "'");
		return value;
	}

	private static int skipBlank(final String[] lines, int i) {
		while (i < lines.length && (isBlank(lines[i]) || isComment(lines[i]))) i++;
		return i;
	}

	private static boolean isBlank(final String line) {
		return line.trim().isEmpty();
	}

	private static boolean isComment(final String line) {
		return line.trim().startsWith("#");
	}

	private static int indent(final String line) {
		int n = 0;
		while (n < line.length() && line.charAt(n) == ' ') n++;
		return n;
	}

	private static String repeat(final char c, final int count) {
		return repeat(new StringBuilder(), c, count).toString();
	}

	private static StringBuilder repeat(final StringBuilder sb, final char c,
		final int count)
	{
		for (int n = 0; n < count; n++) sb.append(c);
		return sb;
	}

	private static IOException error(final int line, final String message) {
		return new IOException("sites.yml, line " + (line + 1) + ": " + message);
	}
}
