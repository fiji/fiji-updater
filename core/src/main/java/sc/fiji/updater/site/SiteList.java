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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.scijava.log.Logger;

import sc.fiji.updater.UpdateSite;

/**
 * Reads the published list of update sites, {@code sites.yml}.
 * <p>
 * This is not a YAML parser, and deliberately so. The file's shape is fixed
 * by the repository that publishes it, so what is read here is that shape,
 * which keeps a YAML library out of the updater's dependencies:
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
 * What it does with anything else is graded by how much is lost, because a
 * site missing from the list is one an installation can no longer find, and
 * the list is read by every updater ever released:
 * </p>
 * <ul>
 * <li>A key it does not know, at the top level or in an entry, is passed over
 * along with anything nested beneath it, and reported once per key as
 * information. That is what lets the list grow a field -- as
 * {@code obsolete} was grown -- without every updater already deployed
 * refusing it.</li>
 * <li>A problem confined to one entry is a warning. An entry without a usable
 * {@code name} or {@code url} is skipped, up to where the next entry starts;
 * a malformed optional value is ignored and the site kept. Either way the
 * rest of the list is still read.</li>
 * <li>Only a file that cannot be read as a list of sites at all -- no
 * {@code sites} list, a top level that is not keys, no entries -- is an
 * error, which fails the whole read. That includes the HTML a captive portal
 * serves in its place.</li>
 * </ul>
 * <p>
 * Comments are read as YAML reads them, on lines of their own or at the end
 * of one, as are blank lines between keys.
 * </p>
 * <p>
 * Note that skipping an entry does not remove the site from an installation
 * that already has it: it only goes unrefreshed, and undiscoverable, until
 * the list is fixed. The list's own CI checks the shape strictly, so none of
 * this should be needed.
 * </p>
 */
final class SiteList {

	/** Indentation of each entry's dash. */
	private static final int ENTRY_INDENT = 2;

	/** Indentation of each entry's keys. */
	private static final int KEY_INDENT = 4;

	/** A comment after a value: whitespace, then a {@code #}. */
	private static final Pattern END_COMMENT = Pattern.compile("\\s+#");

	/** A comment in an unquoted value: a {@code #} at its start or after whitespace. */
	private static final Pattern COMMENT = Pattern.compile("(^|\\s)#");

	private static final Pattern KEY_VALUE =
		Pattern.compile("([A-Za-z][A-Za-z0-9_-]*):(?: +(.*))?");

	private final String[] lines;
	private final Logger log;
	private final Set<String> unknownKeys = new HashSet<>();

	/** The line being read. */
	private int i;

	private SiteList(final String text, final Logger log) {
		this.lines = text.split("\r?\n", -1);
		this.log = log;
	}

	/**
	 * Parses the given {@code sites.yml} content.
	 *
	 * @param text the whole file.
	 * @param log where to report what was passed over or skipped; null for
	 *          standard output and standard error.
	 * @return the sites listed, in the order listed, each marked official.
	 * @throws IOException if the content is not a list of sites at all.
	 */
	static List<UpdateSite> parse(final String text, final Logger log)
		throws IOException
	{
		return new SiteList(text, log).parse();
	}

	private List<UpdateSite> parse() throws IOException {
		List<UpdateSite> sites = null;
		for (skipIgnorable(); i < lines.length; skipIgnorable()) {
			final Matcher m = indent(lines[i]) == 0 ? //
				KEY_VALUE.matcher(lines[i]) : null;
			if (m == null || !m.matches()) {
				throw error(i, "expected a top-level key");
			}
			final String key = m.group(1);
			if (!key.equals("sites")) {
				unknownKey(key, i);
				i++;
				skipNested(0);
				continue;
			}
			if (sites != null) throw error(i, "duplicate 'sites'");
			if (!isEmpty(stripComment(m.group(2)))) {
				throw error(i, "expected the sites on the following lines");
			}
			i++;
			sites = parseSites();
		}
		if (sites == null) throw error(0, "no 'sites' list");
		if (sites.isEmpty()) throw error(0, "no sites listed");
		return sites;
	}

	/** Parses the entries under {@code sites:}, up to the next top-level line. */
	private List<UpdateSite> parseSites() {
		final List<UpdateSite> sites = new ArrayList<>();
		for (skipIgnorable(); i < lines.length &&
			!isTopLevel(lines[i]); skipIgnorable())
		{
			final int start = i;
			if (!isEntryStart(lines[i])) {
				skipToNextEntry();
				warn(start, "skipping " + (i - start == 1 ? "a line" : "lines " +
					(start + 1) + "-" + i) + " belonging to no site");
				continue;
			}
			try {
				sites.add(parseEntry());
			}
			catch (final EntryProblem e) {
				i = Math.max(i, start + 1);
				skipToNextEntry();
				warn(e.line, e.getMessage() + "; skipping the site at line " +
					(start + 1));
			}
		}
		return sites;
	}

	/** Parses the entry starting at the current line. */
	private UpdateSite parseEntry() throws EntryProblem {
		String name = null, url = null, description = null;
		Boolean obsolete = null;
		List<String> maintainers = null;
		// Note: the first key shares the dash's line; read it as if it were
		// indented like the rest.
		String line = spaces(KEY_INDENT) + lines[i].substring(ENTRY_INDENT + 2);
		while (true) {
			final int at = i;
			if (indent(line) != KEY_INDENT) throw new EntryProblem(at, "expected a key");
			final Matcher m = KEY_VALUE.matcher(line.substring(KEY_INDENT));
			if (!m.matches()) throw new EntryProblem(at, "expected 'key: value'");
			final String key = m.group(1);
			final String value = stripComment(m.group(2));
			i++;
			switch (key) {
				case "name":
					if (name != null) throw new EntryProblem(at, "duplicate 'name'");
					name = required(key, value, at);
					break;
				case "url":
					if (url != null) throw new EntryProblem(at, "duplicate 'url'");
					url = required(key, value, at);
					break;
				case "id":
					// Note: not yet used; see "Update site identity" in
					// REMAINING-WORK.md.
					skipNested(KEY_INDENT);
					break;
				case "obsolete":
					if (obsolete != null) {
						warn(at, "ignoring a second 'obsolete'");
					}
					else if ("true".equals(value) || "false".equals(value)) {
						obsolete = Boolean.valueOf(value);
					}
					else warn(at, "ignoring 'obsolete: " + value +
						"'; expected true or false");
					skipNested(KEY_INDENT);
					break;
				case "description":
					if (description != null) {
						warn(at, "ignoring a second 'description'");
						skipNested(KEY_INDENT);
					}
					else description = description(value, at);
					break;
				case "maintainers":
					if (maintainers != null) {
						warn(at, "ignoring a second 'maintainers'");
						skipNested(KEY_INDENT);
					}
					else maintainers = maintainers(value, at);
					break;
				default:
					unknownKey(key, at);
					skipNested(KEY_INDENT);
			}
			// Blank lines and comments may sit between keys; the entry ends at
			// the first line that is not indented beneath it.
			final int next = nextNonIgnorable(i);
			if (next >= lines.length || indent(lines[next]) <= ENTRY_INDENT) break;
			i = next;
			line = lines[i];
		}
		final int start = i;
		if (name == null) throw new EntryProblem(start, "entry has no name");
		if (url == null) throw new EntryProblem(start, "entry has no url");

		final UpdateSite site = new UpdateSite(name, url, null, null,
			description == null ? null : plainText(description),
			maintainers == null || maintainers.isEmpty() ? null : //
				plainText(String.join(", ", maintainers)), 0L);
		site.setOfficial(true);
		site.setObsolete(obsolete != null && obsolete);
		return site;
	}

	/** Reads a value the entry cannot do without. */
	private String required(final String key, final String value,
		final int line) throws EntryProblem
	{
		final String s = quoted(value);
		if (s == null) {
			throw new EntryProblem(line, "'" + key + "' is not a double-quoted string");
		}
		if (s.isEmpty()) throw new EntryProblem(line, "'" + key + "' is empty");
		return s;
	}

	/** Reads a description: folded ({@code >-}), or a quoted string. */
	private String description(final String value, final int line) {
		if (">-".equals(value)) {
			final String folded = folded();
			if (folded.isEmpty()) warn(line, "ignoring an empty 'description'");
			return folded.isEmpty() ? null : folded;
		}
		final String s = quoted(value);
		if (s == null) {
			warn(line, "ignoring a 'description' that is neither '>-' nor a " +
				"double-quoted string");
			skipNested(KEY_INDENT);
		}
		return s;
	}

	/** Reads the list of maintainers on the lines following the key. */
	private List<String> maintainers(final String value, final int line) {
		final List<String> result = new ArrayList<>();
		if (!isEmpty(value)) {
			warn(line, "ignoring 'maintainers' that are not a list on the " +
				"following lines");
			skipNested(KEY_INDENT);
			return result;
		}
		for (int next = nextNonIgnorable(i); next < lines.length &&
			indent(lines[next]) > KEY_INDENT; next = nextNonIgnorable(i))
		{
			i = next + 1;
			final String item = lines[next];
			final String s = indent(item) == KEY_INDENT + 2 && //
				item.startsWith("- ", KEY_INDENT + 2) ? //
					quoted(stripComment(item.substring(KEY_INDENT + 4))) : null;
			if (s == null) {
				warn(next, "ignoring a maintainer that is not '- \"...\"'");
				skipNested(KEY_INDENT + 2);
			}
			else result.add(s);
		}
		return result;
	}

	/**
	 * Reads a folded block scalar ({@code >-}) from the current line on.
	 * <p>
	 * Folding follows YAML: a single line break between two lines at the
	 * block's indentation becomes a space; an empty line becomes a line break;
	 * a line indented further keeps its line breaks and its extra indentation.
	 * Trailing line breaks are stripped, which is what the {@code -} asks for.
	 * </p>
	 */
	private String folded() {
		final StringBuilder out = new StringBuilder();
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
				if (indent <= KEY_INDENT) break;
				blockIndent = indent;
			}
			if (indent < blockIndent) break;
			final String content = line.substring(blockIndent);
			final boolean moreIndented = indent > blockIndent;
			if (first) {
				out.append(newlines(empties));
				first = false;
			}
			else if (moreIndented || previousMoreIndented) {
				out.append(newlines(empties + 1));
			}
			else if (empties > 0) {
				out.append(newlines(empties));
			}
			else out.append(' ');
			out.append(content);
			empties = 0;
			previousMoreIndented = moreIndented;
		}
		// Note: blank lines after the block belong to whatever follows it.
		i -= empties;
		return out.toString();
	}

	/**
	 * Reads a double-quoted scalar, the only kind of single-line value the
	 * list uses; null if the value is not one.
	 */
	private static String quoted(final String value) {
		if (value == null || value.length() < 2 || !value.startsWith("\"") ||
			!value.endsWith("\""))
		{
			return null;
		}
		final StringBuilder sb = new StringBuilder();
		for (int j = 1; j < value.length() - 1; j++) {
			final char c = value.charAt(j);
			if (c == '"') return null;
			if (c != '\\') {
				sb.append(c);
				continue;
			}
			if (++j >= value.length() - 1) return null;
			final char e = value.charAt(j);
			switch (e) {
				case '"': case '\\': case '/': sb.append(e); break;
				case 'n': sb.append('\n'); break;
				case 't': sb.append('\t'); break;
				default: return null;
			}
		}
		return sb.toString();
	}

	/**
	 * Removes an end-of-line comment from a value: a {@code #} preceded by
	 * whitespace, outside a double-quoted string, and everything after it.
	 * <p>
	 * Note: a value that starts a quoted string it never closes, or has
	 * something other than a comment after it, is returned as it is, so that
	 * {@link #quoted} refuses it.
	 * </p>
	 */
	static String stripComment(final String value) {
		if (value == null) return null;
		if (value.startsWith("\"")) {
			final int end = closingQuote(value);
			if (end < 0) return value;
			final String rest = value.substring(end);
			return rest.trim().isEmpty() || END_COMMENT.matcher(rest).lookingAt() ? //
				value.substring(0, end) : value;
		}
		final Matcher m = COMMENT.matcher(value);
		return (m.find() ? value.substring(0, m.start()) : value).trim();
	}

	/** Index just past the closing quote of a leading quoted string, or -1. */
	private static int closingQuote(final String value) {
		for (int j = 1; j < value.length(); j++) {
			final char c = value.charAt(j);
			if (c == '\\') j++;
			else if (c == '"') return j + 1;
		}
		return -1;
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

	// -- Moving through the lines --

	private void skipIgnorable() {
		i = nextNonIgnorable(i);
	}

	private int nextNonIgnorable(int line) {
		while (line < lines.length && isIgnorable(lines[line])) line++;
		return line;
	}

	/**
	 * Passes over whatever is nested beneath a key at the given indentation,
	 * including blank lines and comments with more nested lines after them.
	 */
	private void skipNested(final int keyIndent) {
		for (int next = nextNonIgnorable(i); next < lines.length &&
			indent(lines[next]) > keyIndent; next = nextNonIgnorable(i))
		{
			i = next + 1;
		}
	}

	/** Advances to the start of the next entry, or the end of the list. */
	private void skipToNextEntry() {
		while (i < lines.length && !isEntryStart(lines[i]) &&
			(isIgnorable(lines[i]) || !isTopLevel(lines[i]))) i++;
	}

	/**
	 * Whether the line starts at the left margin. Note that any leading
	 * whitespace counts against it, tabs included: YAML forbids tabs for
	 * indentation, but a tab-indented line is still plainly inside an entry.
	 */
	private static boolean isTopLevel(final String line) {
		return !line.isEmpty() && !Character.isWhitespace(line.charAt(0));
	}

	private static boolean isEntryStart(final String line) {
		return indent(line) == ENTRY_INDENT && line.startsWith("- ", ENTRY_INDENT);
	}

	private static boolean isIgnorable(final String line) {
		return isBlank(line) || line.trim().startsWith("#");
	}

	private static boolean isBlank(final String line) {
		return line.trim().isEmpty();
	}

	private static boolean isEmpty(final String value) {
		return value == null || value.trim().isEmpty();
	}

	private static int indent(final String line) {
		int n = 0;
		while (n < line.length() && line.charAt(n) == ' ') n++;
		return n;
	}

	private static String spaces(final int count) {
		return new String(new char[count]).replace('\0', ' ');
	}

	private static String newlines(final int count) {
		return new String(new char[count]).replace('\0', '\n');
	}

	// -- Reporting --

	private void unknownKey(final String key, final int line) {
		if (!unknownKeys.add(key)) return;
		final String message = where(line) + "ignoring '" + key + "', which " +
			"this version of the updater does not know";
		if (log != null) log.info(message);
		else System.out.println("[INFO] " + message);
	}

	private void warn(final int line, final String message) {
		if (log != null) log.warn(where(line) + message);
		else System.err.println("[WARNING] " + where(line) + message);
	}

	private static IOException error(final int line, final String message) {
		return new IOException(where(line) + message);
	}

	private static String where(final int line) {
		return "sites.yml, line " + (line + 1) + ": ";
	}

	/** A problem confined to one entry, which costs only that entry. */
	private static final class EntryProblem extends Exception {

		private final int line;

		private EntryProblem(final int line, final String message) {
			super(message);
			this.line = line;
		}
	}
}
