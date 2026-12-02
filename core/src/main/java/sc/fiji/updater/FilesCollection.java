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

package sc.fiji.updater;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.StreamSupport;
import java.util.zip.GZIPOutputStream;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.TransformerConfigurationException;

import org.scijava.log.Logger;
import org.scijava.log.StderrLogService;
import org.xml.sax.SAXException;

import sc.fiji.updater.Conflicts.Conflict;
import sc.fiji.updater.FileObject.Action;
import sc.fiji.updater.FileObject.Status;
import sc.fiji.updater.action.InstallOrUpdate;
import sc.fiji.updater.action.KeepAsIs;
import sc.fiji.updater.action.Remove;
import sc.fiji.updater.action.Uninstall;
import sc.fiji.updater.action.Upload;
import sc.fiji.updater.app.AppLayout;
import sc.fiji.updater.app.Platforms;
import sc.fiji.updater.channel.ChannelManifest;
import sc.fiji.updater.channel.ChannelState;
import sc.fiji.updater.channel.Channels;
import sc.fiji.updater.internal.DependencyAnalyzer;
import sc.fiji.updater.internal.UpdaterUtil;
import sc.fiji.updater.progress.Progress;
import sc.fiji.updater.progress.UpdateCanceledException;
import sc.fiji.updater.site.UpdateSiteNetwork;
import sc.fiji.updater.ui.UpdaterConsole;
import sc.fiji.updater.upload.UploaderService;
import sc.fiji.updater.xml.XMLFileDownloader;
import sc.fiji.updater.xml.XMLFileReader;
import sc.fiji.updater.xml.XMLFileWriter;

/**
 * This class represents the database of available {@link FileObject}s.
 * <p>
 * By itself, a {@code FilesCollection} is fairly naive. If built around an
 * existing installation, the first action to take after instantiation is often
 * {@link #tryLoadingCollection()} - which will then recognize update sites,
 * etc...
 * </p>
 * <p>
 * After any updates to the {@code FilesCollection}, the {@link #write()} method
 * is used to persist configuration state to the {@code db.xml.gz} on disk. 
 * To rebuild the {@code FilesCollection} after such a modification, use
 * {@link #reloadCollectionAndChecksum(Progress)}. This will, for example,
 * provide {@link FileObject} instances for newly added update sites that are
 * not yet installed. To make actual file changes (not just modifications to the
 * database) you must first stage them with 
 * {@link FileObject#stageForUninstall(FilesCollection)} or
 * {@link FileObject#stageForUpdate(FilesCollection, boolean)}. At that point,
 * an {@link sc.fiji.updater.Installer} can be used to create an
 * {@code update} directory reflecting the staged changes, and apply them if
 * needed.
 * </p>
 * <p>
 * Note that which files are incorporated into the {@code FilesCollection} is
 * based on the behavior of the {@link Checksummer}.
 * </p>
 * 
 * @author Johannes Schindelin
 */
public class FilesCollection implements Iterable<FileObject> {

	/**
	 * The files, keyed by filename, in the order they were added.
	 * <p>
	 * Owned rather than inherited from: extending {@code LinkedHashMap} put the
	 * whole {@code Map} API -- putAll, entrySet, merge, computeIfAbsent -- on
	 * the updater's public surface, and forced the get/put/remove overrides
	 * below to exist only in order to re-narrow types the superclass had
	 * widened.
	 * </p>
	 */
	private final Map<String, FileObject> byFilename = new LinkedHashMap<>();

	static {
		XMLFileWriter.prepare();
	}

	public final static String DEFAULT_UPDATE_SITE =
		UpdateSiteNetwork.MAIN_SITE_NAME;
	private final File appRoot;
	private String mirror;
	private ChannelState declaredChannelState;
	private List<String> channels;
	private boolean channelListUnreadable;
	private ChannelState pinnedChannelState;
	public final Logger log;
	final Set<FileObject> ignoredConflicts = new HashSet<>();
	protected List<Conflict> conflicts = new ArrayList<>();

	private Map<String, UpdateSite> updateSites;
	private boolean updateSitesChanged = false;

	private DependencyAnalyzer dependencyAnalyzer;

	private final String platform;
	private final Set<String> activePlatforms;

	/**
	 * This constructor takes the app root primarily for testing purposes.
	 * 
	 * @param appRoot the application base directory
	 */
	public FilesCollection(final File appRoot) {
		this(UpdaterConsole.getLogger(), appRoot);
	}

	/**
	 * This constructor takes the app root primarily for testing purposes.
	 * 
	 * @param log the log service
	 * @param appRoot the application base directory
	 */
	public FilesCollection(final Logger log, final File appRoot) {
		this.log = log == null ? new StderrLogService() : log;
		this.appRoot = appRoot;

		platform = Platforms.current();
		activePlatforms = Platforms.inferActive(appRoot);

		updateSites = new LinkedHashMap<>();
		final UpdateSite updateSite =
			addUpdateSite(DEFAULT_UPDATE_SITE, UpdaterUtil.MAIN_URL, null, null,
				timestamp());
		updateSite.setOfficial(true);
	}

	public File getAppRoot() {
		return appRoot;
	}

	// -- Where this installation reads its update sites from --

	/**
	 * The mirror this installation reads from, or null for the canonical
	 * sources.
	 *
	 * @see #setMirror(String)
	 */
	public String getMirror() {
		return mirror;
	}

	/**
	 * Chooses the mirror this installation reads from.
	 * <p>
	 * One choice covers every site: a mirror is a stretch of URL space rather
	 * than an arrangement with a particular site, so the sites a mirror carries
	 * are read from it and the rest are read canonically. Nothing about a site
	 * changes -- the choice is the installation's, it is recorded once, and
	 * switching it is this one setting rather than a rewrite of every site's
	 * URL.
	 * </p>
	 *
	 * @param mirror a first element of {@link UpdateSiteNetwork#MIRRORS}, or
	 *          null to read canonically.
	 */
	public void setMirror(final String mirror) {
		if (mirror != null && !UpdateSiteNetwork.isKnownMirror(mirror)) {
			throw new IllegalArgumentException("Not a known mirror: " + mirror);
		}
		if (!Objects.equals(this.mirror, mirror)) setUpdateSitesChanged(true);
		this.mirror = mirror;
	}

	/**
	 * Where to read the given update site from: its own URL, or the chosen
	 * mirror's URL for it.
	 * <p>
	 * Note: everything that <em>reads</em> a site goes through here, and nothing
	 * that writes one does. An upload addresses the site itself, because a
	 * mirror is a copy that lags, and publishing against a stale index is how an
	 * update site loses files.
	 * </p>
	 */
	public String sourceURL(final UpdateSite site) {
		if (mirror == null) return site.getURL();
		final String mirrored =
			UpdateSiteNetwork.mirrored(UpdateSite.canonicalURL(site.getURL()), mirror);
		// A mirror carries what it carries; anything else is read canonically.
		return mirrored == null ? site.getURL() : mirrored;
	}

	/** Where to read the given site's index from. See {@link #sourceURL}. */
	public String indexURL(final UpdateSite site) {
		return sourceURL(site) + site.getIndexPath();
	}

	/**
	 * Where to read the given site's current channel from. See
	 * {@link #sourceURL}.
	 */
	public String channelURL(final UpdateSite site) {
		final String source = sourceURL(site);
		return site.getChannel() == null ? source : source + site.getChannel() + "/";
	}

	// -- Asking an installation what it follows --

	/**
	 * The names of the update sites the installation at the app root follows.
	 * <p>
	 * A convenience for callers outside the updater -- a plugin asking whether
	 * the site shipping it is subscribed to, say -- that would otherwise
	 * assemble a {@link FilesCollection} of their own.
	 * </p>
	 *
	 * @throws IOException if the installation's index cannot be read.
	 */
	public static Collection<String> activeUpdateSites() throws IOException {
		return activeUpdateSites(AppLayout.appRoot());
	}

	/**
	 * As {@link #activeUpdateSites()}, for a given installation.
	 *
	 * @param appRoot the application base directory.
	 * @throws IOException if the installation's index cannot be read.
	 */
	public static Collection<String> activeUpdateSites(final File appRoot)
		throws IOException
	{
		return load(appRoot).getUpdateSiteNames(false);
	}

	/**
	 * Whether the installation at the app root follows the named update site.
	 *
	 * @param name the update site's name.
	 * @throws IOException if the installation's index cannot be read.
	 */
	public static boolean isUpdateSiteActive(final String name)
		throws IOException
	{
		return isUpdateSiteActive(name, AppLayout.appRoot());
	}

	/**
	 * As {@link #isUpdateSiteActive(String)}, for a given installation.
	 *
	 * @param name the update site's name.
	 * @param appRoot the application base directory.
	 * @throws IOException if the installation's index cannot be read.
	 */
	public static boolean isUpdateSiteActive(final String name,
		final File appRoot) throws IOException
	{
		return load(appRoot).getUpdateSite(name, false) != null;
	}

	/**
	 * Reads an installation's index.
	 * <p>
	 * Note: deliberately re-read on every call rather than cached. Which sites
	 * an installation follows is exactly what the updater changes, so a cached
	 * answer is stale from the first time the user edits their subscriptions --
	 * and reading the index costs milliseconds.
	 * </p>
	 */
	private static FilesCollection load(final File appRoot) throws IOException {
		final FilesCollection files = new FilesCollection(appRoot);
		try {
			files.read();
		}
		catch (final FileNotFoundException e) {
			// No index yet: the installation follows what the constructor seeded,
			// and nothing more.
		}
		catch (final ParserConfigurationException | SAXException e) {
			throw new IOException("Could not read the index of " + appRoot, e);
		}
		return files;
	}

	/**
	 * Gets the update channel this collection resolves update sites against:
	 * whatever {@link #pinChannel} named, or failing that the channel the
	 * installation declares.
	 * <p>
	 * Note that the result may be {@link ChannelState#isKnown() unknown}, which
	 * callers must not confuse with the base channel; see {@link ChannelState}.
	 * </p>
	 */
	/**
	 * Overrides, for reading, the channel this collection resolves update sites
	 * against, without changing the installation itself.
	 * <p>
	 * Affects resolution only. What gets <em>published</em> follows the channel
	 * the installation declares, never this: see
	 * {@link #getDeclaredChannelState()}.
	 * </p>
	 *
	 * @param channel the channel, or null for the base channel.
	 * @see ChannelState#pinned(String)
	 */
	public void pinChannel(final String channel) {
		pinnedChannelState = ChannelState.pinned(channel);
	}

	/**
	 * The update channels in existence, newest first, as published by the core
	 * update site.
	 * <p>
	 * Fetched once per collection, on first use. The core site is the authority
	 * on both which channels exist and what order they came in, and it has to be:
	 * an updater is always built before the channels that come after it, so an
	 * installation deciding from a list compiled into its updater would dead-end
	 * the moment that updater predated the next codename.
	 * </p>
	 * <p>
	 * This is why the list lives here rather than in a static on {@link Channels}
	 * -- it is a property of the network an installation is on, it requires a
	 * fetch to learn, and asking the installation for it is what makes the fetch
	 * happen. A static could be read before anything had primed it, and would
	 * then quietly answer with an ordering that skips every channel it had not
	 * been told about.
	 * </p>
	 * <p>
	 * A core site with no manifest yields an empty list, which is to say "no
	 * channel exists". So does one whose manifest cannot be read, but that is
	 * not the same answer, and {@link #isChannelListUnreadable()} tells the two
	 * apart. There is deliberately no compiled-in list to fall back on: it could
	 * only ever say what this updater was built knowing, which is never the
	 * answer once a newer channel has been minted, and a stale ordering is worse
	 * than no ordering at all.
	 * </p>
	 */
	public List<String> getChannels() {
		if (channels == null) {
			final UpdateSite core = getCoreSite();
			final ChannelManifest manifest = core == null
				? ChannelManifest.absent() : ChannelManifest.read(sourceURL(core));
			channels = manifest.isPresent() ? manifest.channels()
				: Collections.<String> emptyList();
			channelListUnreadable = manifest.isUnreadable();
		}
		return channels;
	}

	/**
	 * Whether the core site's channel list could not be read, so that the empty
	 * {@link #getChannels()} it leaves behind means "we could not find out"
	 * rather than "no channel exists".
	 */
	public boolean isChannelListUnreadable() {
		getChannels();
		return channelListUnreadable;
	}

	/**
	 * Whether update channels exist, or might.
	 * <p>
	 * The question to ask before treating an installation whose channel is
	 * {@link ChannelState#isKnown() unknown} as harmless. While no channel exists
	 * there is only the base channel to read, so not knowing costs nothing. Once
	 * one does, guessing is how an installation gets resolved against an older
	 * edition than the one it has. And a channel list that could not be read
	 * has to count as "might": answering "none exist" from a failed fetch is
	 * that same downgrade, reached through a network error.
	 * </p>
	 */
	public boolean channelsMayExist() {
		return Channels.anyExist(getChannels()) || channelListUnreadable;
	}

	/**
	 * Why resolving update sites is refused for an installation whose channel
	 * is unknown, for the start of a message to a person.
	 */
	public String unknownChannelReason() {
		return isChannelListUnreadable()
			? "Cannot determine which update channel this installation follows, " +
				"and the list of channels could not be read from the core update site"
			: "Cannot determine which update channel this installation follows";
	}

	/**
	 * The core update site: the one that ships the application itself.
	 * <p>
	 * It is the authority on which channels exist, it is what an upgrade is
	 * offered from, and it is the one site whose index is never read from an
	 * older channel than the installation follows. Everything that needs to
	 * single it out asks here, so that the question of how it is identified --
	 * see {@link UpdateSiteNetwork#isCoreSite} -- is answered in one place rather
	 * than by a name comparison scattered across the callers.
	 * </p>
	 *
	 * @return the core site, or null if this installation has none, which a
	 *         synthetic or badly damaged one may not.
	 */
	public UpdateSite getCoreSite() {
		UpdateSite byName = null;
		for (final UpdateSite site : getUpdateSites(false)) {
			// The URL is the stronger claim, so a site matching it wins outright;
			// a name match is only accepted once nothing else has spoken up.
			if (UpdateSiteNetwork.isMainSite(site.getURL())) return site;
			if (byName == null && DEFAULT_UPDATE_SITE.equals(site.getName())) {
				byName = site;
			}
		}
		return byName;
	}

	/** Whether the given site is this installation's {@link #getCoreSite core}. */
	public boolean isCoreSite(final UpdateSite site) {
		if (site == null) return false;
		final UpdateSite core = getCoreSite();
		return core != null && core.getName().equals(site.getName());
	}

	/**
	 * The channels to try when reading the given site's index, in order.
	 * <p>
	 * Third-party sites fall back downward to the base channel; the core site
	 * does not fall back at all. See {@link Channels#coreCandidates} for why the
	 * two are not the same question.
	 * </p>
	 */
	public List<String> candidates(final UpdateSite site) {
		return isCoreSite(site) ? Channels.coreCandidates(getChannel())
			: Channels.candidates(getChannels(), getChannel());
	}

	/**
	 * Overrides the channel list, instead of reading it from the core update
	 * site. Chiefly for callers that already have it, and for tests.
	 */
	public void setChannels(final List<String> channels) {
		this.channels = channels;
		channelListUnreadable = false;
	}

	/**
	 * The channel this installation declares it follows, ignoring any override.
	 * <p>
	 * This is the one that governs publishing. An override says which remote
	 * index to read; it says nothing about which versions are actually installed
	 * here, and the index an upload generates is built from those. Publishing
	 * against an override would therefore assert, of some channel, a set of
	 * versions this installation may never have had.
	 * </p>
	 * <p>
	 * The way to publish for another channel is to move the installation to it
	 * and update, which is what makes the assertion true, and is the same
	 * sequence a maintainer follows in the GUI.
	 * </p>
	 */
	public ChannelState getDeclaredChannelState() {
		if (declaredChannelState == null) {
			declaredChannelState = ChannelState.read(appRoot);
		}
		return declaredChannelState;
	}

	public ChannelState getChannelState() {
		return pinnedChannelState != null ? pinnedChannelState
			: getDeclaredChannelState();
	}

	/**
	 * Gets the name of this installation's update channel, or null for the base
	 * channel.
	 * <p>
	 * Returns null when the channel is unknown as well, so this is only
	 * appropriate where treating an undeterminable channel as the base one is
	 * harmless -- displaying a URL, say. Anything that resolves an index must
	 * consult {@link #getChannelState()} and refuse to proceed when the channel
	 * is unknown.
	 * </p>
	 */
	public String getChannel() {
		return getChannelState().channel();
	}

	public UpdateSite addUpdateSite(final String name, final String url,
		final String sshHost, final String uploadDirectory, final long timestamp)
	{
		final UpdateSite site = new UpdateSite(name, url, sshHost, uploadDirectory,
				null, null, timestamp);
		site.setActive(true);
		return addUpdateSite(site);
	}

	public UpdateSite addUpdateSite(UpdateSite site) {
		addUpdateSite(site.getName(), site);
		return site;
	}

	protected void addUpdateSite(final String name, final UpdateSite updateSite) {
		UpdateSite already = updateSites.get(name);
		updateSite.rank = already != null ? already.rank : updateSites.size();
		if (already != null) updateSite.setOfficial(already.isOfficial());
		updateSites.put(name,  updateSite);
		if (updateSite != already) setUpdateSitesChanged(true);
	}

	public void renameUpdateSite(final String oldName, final String newName) {
		if (getUpdateSite(newName, true) != null) throw new RuntimeException(
			"Update site " + newName + " exists already!");
		if (getUpdateSite(oldName, true) == null) throw new RuntimeException(
			"Update site " + oldName + " does not exist!");

		// handle all files
		for (final FileObject file : this)
			if (oldName.equals(file.getUpdateSite())) file.setUpdateSite(newName);

		// preserve order
		final Map<String, UpdateSite> oldMap = updateSites;
		updateSites = new LinkedHashMap<>();
		for (final String name : oldMap.keySet()) {
			final UpdateSite site = oldMap.get(name);
			if (name.equals(oldName)) site.setName(newName);
			addUpdateSite(site.getName(), site);
		}
	}

	/**
	 * Points every file that named one update site at that site's new name.
	 * <p>
	 * The file-to-site association is the site's <em>name</em>, so renaming a
	 * site without this leaves its files claiming a site that no longer exists.
	 * Unlike {@link #renameUpdateSite}, this touches only the files: the caller
	 * owns the site list and renames the sites themselves.
	 * </p>
	 * <p>
	 * Note: the whole map is applied at once, from the names as they were. A
	 * rename at a time would be wrong, because the point at which two sites
	 * momentarily share a name is exactly the point at which their files can no
	 * longer be told apart -- which is the case this exists to survive.
	 * </p>
	 *
	 * @param renames old site name to new site name.
	 */
	public void renameUpdateSiteReferences(final Map<String, String> renames) {
		if (renames.isEmpty()) return;
		for (final FileObject file : this) {
			final String site = renames.get(file.getUpdateSite());
			if (site != null) file.setUpdateSite(site);
			final String original = renames.get(file.getOriginalUpdateSite());
			if (original != null) file.setOriginalUpdateSite(original);
		}
	}

	public void removeUpdateSite(final String name) {
		for (final FileObject file : clone(forUpdateSite(name))) {
			file.removeFromUpdateSite(name, this);
		}
		updateSites.remove(name);
		setUpdateSitesChanged(true);

		// update rank
		int counter = 1;
		for (final Map.Entry<String, UpdateSite> entry : updateSites.entrySet()) {
			entry.getValue().rank = counter++;
		}
	}

	public void replaceUpdateSites(List<UpdateSite> sites) {
		updateSites.clear();
		sites.forEach(site -> addUpdateSite(site));
	}

	public UpdateSite getUpdateSite(final String name, final boolean evenDisabled) {
		if (name == null) return null;
		final UpdateSite site = updateSites.get(name);
		return evenDisabled || site == null || site.isActive() ? site : null;
	}

	/** Gets the names of known update sites. */
	public Collection<String> getUpdateSiteNames(final boolean evenDisabled) {
		if (evenDisabled) return updateSites.keySet();
		final List<String> result = new ArrayList<>();
		final Iterator<java.util.Map.Entry<String, UpdateSite>> it = updateSites.entrySet().iterator();
		while (it.hasNext()) {
			java.util.Map.Entry<String, UpdateSite> entry = it.next();
			if (entry.getValue().isActive()) result.add(entry.getKey());
		}
		return result;
	}

	/** Gets the list of known update sites. */
	public Collection<UpdateSite> getUpdateSites(final boolean evenDisabled) {
		if (evenDisabled) return updateSites.values();
		final List<UpdateSite> result = new ArrayList<>();
		for (final UpdateSite site : updateSites.values()) {
			if (site.isActive()) result.add(site);
		}
		return result;
	}

	/**
	 * The active update sites serving their content over plain HTTP.
	 * <p>
	 * Nothing refuses these -- see {@link UpdateSite#isInsecure()} -- but both
	 * user interfaces say which ones they are at startup.
	 * </p>
	 *
	 * @return the insecure sites, in the order the collection holds them
	 */
	public Collection<UpdateSite> insecureSites() {
		final List<UpdateSite> result = new ArrayList<>();
		for (final UpdateSite site : getUpdateSites(false)) {
			if (site.isInsecure()) result.add(site);
		}
		return result;
	}

	public Collection<String> getSiteNamesToUpload() {
		final Collection<String> set = new HashSet<>();
		for (final FileObject file : toUpload(false))
			set.add(file.getUpdateSite());
		for (final FileObject file : toRemove())
			set.add(file.getUpdateSite());
		// keep the update sites' order
		final List<String> result = new ArrayList<>();
		for (final String name : getUpdateSiteNames(false))
			if (set.contains(name)) result.add(name);
		if (result.size() != set.size()) throw new RuntimeException(
			"Unknown update site in " + set.toString() + " (known: " +
				result.toString() + ")");
		return result;
	}

	public boolean hasUploadableSites() {
		for (final UpdateSite site : updateSites.values())
			if (site.isActive() && site.isUploadable()) return true;
		return false;
	}

	public boolean hasUpdateSitesChanges() {
		return updateSitesChanged;
	}

	public void setUpdateSitesChanged(boolean updateSitesChanged) {
		this.updateSitesChanged = updateSitesChanged;
	}

	/**
	 * Deactivates the given update site.
	 * 
	 * @param site the site to deactivate
	 * @return the number of files marked for update/install/uninstall
	 */
	public int deactivateUpdateSite(final UpdateSite site) {
		if (!site.isActive()) return 0;
		final List<FileObject> list = new ArrayList<>();
		final String updateSite = site.getName();
		for (final FileObject file : forUpdateSite(updateSite)) {
			list.add(file);
		}
		for (final FileObject file : list) {
			file.removeFromUpdateSite(updateSite, this);
		}
		site.setActive(false);
		return list.size();
	}

	/**
	 * Activate the given update site.
	 * 
	 * @param updateSite the update site to activate
	 * @param progress the object to display the progress
	 * @throws ParserConfigurationException
	 * @throws IOException
	 * @throws SAXException
	 */
	public void activateUpdateSite(final UpdateSite updateSite, final Progress progress)
			throws ParserConfigurationException, IOException, SAXException {
		if (updateSite.isActive()) return;
		updateSite.setActive(true);
		reReadUpdateSite(updateSite.getName(), progress);
		markForUpdate(updateSite.getName(), false);
	}

	private void markForUpdate(final String updateSite, final boolean evenForcedUpdates) {
		for (final FileObject file : forUpdateSite(updateSite)) {
			if ((file.isUpdateable(evenForcedUpdates) || file.getStatus()
					.isValid(Action.INSTALL))
					&& file.isActivePlatform(this)) {
				file.setFirstValidAction(this, Action.UPDATE,
					Action.UNINSTALL, Action.INSTALL);
			}
		}
	}

	public void reReadUpdateSite(final String name, final Progress progress) throws ParserConfigurationException, IOException, SAXException {
		new XMLFileReader(this).read(name);
		final List<String> filesFromSite = new ArrayList<>();
		for (final FileObject file : forUpdateSite(name))
			filesFromSite.add(file.getLocalFilename() != null ? file.getLocalFilename() : file.getFilename());
		final Checksummer checksummer =
			new Checksummer(this, progress);
		checksummer.updateFromLocal(filesFromSite);
	}

	public String protocolsMissingUploaders(final UploaderService uploaderService, final Progress progress) {
		final Map<String, Set<String>> map = new LinkedHashMap<>();
		for (final Map.Entry<String, UpdateSite> entry : updateSites.entrySet()) {
			final UpdateSite site = entry.getValue();
			if (!site.isUploadable()) continue;
			final String protocol = site.getUploadProtocol();
			try {
				uploaderService.installUploader(protocol, this, progress);
			} catch (IllegalArgumentException e) {
				Set<String> set = map.get(protocol);
				if (set == null) {
					set = new LinkedHashSet<>();
					map.put(protocol, set);
				}
				set.add(entry.getKey());
			}
		}
		if (map.size() == 0) return null;
		final StringBuilder builder = new StringBuilder();
		builder.append(prefixUpdate("").isDirectory() ? "Uploads via these protocols require a restart:\n" : "Missing uploaders:\n");
		for (final Map.Entry<String, Set<String>> entry : map.entrySet()) {
			final String list = Arrays.toString(entry.getValue().toArray());
			builder.append("'").append(entry.getKey()).append("': ").append(list).append("\n");
		}
		return builder.toString();
	}

	public Set<GroupAction> getValidActions() {
		final Set<GroupAction> actions = new LinkedHashSet<>();
		actions.add(KeepAsIs.INSTANCE);
		boolean hasChanges = hasChanges(), hasUploadOrRemove = hasUploadOrRemove();
		if (!hasUploadOrRemove) {
			actions.add(InstallOrUpdate.INSTANCE);
		}
		if (hasUploadOrRemove || !hasChanges) {
			final Collection<String> siteNames = getSiteNamesToUpload();
			final Map<String, UpdateSite> updateSites;
			if (siteNames.size() == 0) updateSites = this.updateSites;
			else {
				updateSites = new LinkedHashMap<>();
				for (final String name : siteNames) {
					updateSites.put(name, getUpdateSite(name, true));
				}
			}
			for (final UpdateSite updateSite : getUpdateSites(false)) {
				if (updateSite.isUploadable()) {
					final String name = updateSite.getName();
					actions.add(new Upload(name));
					actions.add(new Remove(name));
				}
			}
		}
		if (!hasUploadOrRemove) {
			actions.add(Uninstall.INSTANCE);
		}
		return actions;
	}

	public Set<GroupAction> getValidActions(final Iterable<FileObject> selected) {
		final Set<GroupAction> actions = getValidActions();
		for (final Iterator<GroupAction> iter = actions.iterator(); iter.hasNext(); ) {
			final GroupAction action = iter.next();
			for (final FileObject file : selected) {
				if (!action.isValid(this, file)) {
					iter.remove();
					break;
				}
			}
		}
		return actions;
	}

	public void read() throws IOException, ParserConfigurationException,
		SAXException
	{
		read(prefix(UpdaterUtil.XML_COMPRESSED));
	}

	public void read(final File file) throws IOException,
		ParserConfigurationException, SAXException
	{
		read(new FileInputStream(file));
	}

	public void read(final FileInputStream in) throws IOException,
		ParserConfigurationException, SAXException
	{
		new XMLFileReader(this).read(in);
		in.close();
	}

	public void write() throws IOException, SAXException,
		TransformerConfigurationException
	{
		final File out = prefix(UpdaterUtil.XML_COMPRESSED);
		final File tmp = prefix(UpdaterUtil.XML_COMPRESSED + ".tmp");
		new XMLFileWriter(this).write(new GZIPOutputStream(
				new FileOutputStream(tmp)), true);
		if (out.exists() && !out.delete())
			out.renameTo(prefix(UpdaterUtil.XML_COMPRESSED + ".backup"));
		tmp.renameTo(out);
		setUpdateSitesChanged(false);
	}

	public FilesCollection clone(final Iterable<FileObject> iterable) {
		final FilesCollection result = new FilesCollection(appRoot);
		for (final FileObject file : iterable)
			result.add(file);
		for (final String name : updateSites.keySet())
			result.updateSites.put(name, (UpdateSite) updateSites.get(name).clone());
		return result;
	}

	public Iterable<FileObject> toUploadOrRemove() {
		return filter(is(Action.UPLOAD).or(is(Action.REMOVE)));
	}

	public Iterable<FileObject> toUpload() {
		return toUpload(false);
	}

	public Iterable<FileObject> toUpload(final boolean includeMetadataChanges) {
		if (!includeMetadataChanges) return filter(is(Action.UPLOAD));
		return filter(is(Action.UPLOAD).or(file -> file.isMetadataChanged() &&
			file.isUploadable(this, false)));
	}

	public Iterable<FileObject> toUpload(final String updateSite) {
		return filter(is(Action.UPLOAD).and(isUpdateSite(updateSite)));
	}

	public Iterable<FileObject> toUninstall() {
		return filter(is(Action.UNINSTALL));
	}

	Iterable<FileObject> toRemove() {
		return filter(is(Action.REMOVE));
	}

	public Iterable<FileObject> toUpdate() {
		return filter(is(Action.UPDATE));
	}

	public Iterable<FileObject> upToDate() {
		return filter(is(Status.INSTALLED).and(file -> !file.actionSpecified()));
	}

	public Iterable<FileObject> toInstall() {
		return filter(is(Action.INSTALL));
	}

	public Iterable<FileObject> toInstallOrUpdate() {
		return filter(oneOf(Action.INSTALL, Action.UPDATE));
	}

	public Iterable<FileObject> notHidden() {
		return filter(is(Status.OBSOLETE_UNINSTALLED).negate().and(doesPlatformMatch()));
	}

	public Iterable<FileObject> uninstalled() {
		return filter(is(Status.NOT_INSTALLED));
	}

	public Iterable<FileObject> installed() {
		return filter(oneOf(Status.LOCAL_ONLY, Status.NOT_INSTALLED).negate());
	}

	public Iterable<FileObject> locallyModified() {
		return filter(oneOf(Status.MODIFIED,
			Status.OBSOLETE_MODIFIED));
	}

	public Iterable<FileObject> forUpdateSite(final String name) {
		return forUpdateSite(name, false);
	}

	public Iterable<FileObject> forUpdateSite(final String name, boolean includeObsoletes) {
		final Predicate<FileObject> filter =
			doesPlatformMatch().and(isUpdateSite(name));
		if (!includeObsoletes) {
			return filter(is(Status.OBSOLETE_UNINSTALLED).negate().and(filter));
		}
		// make sure that overridden records are kept
		List<FileObject> result = new ArrayList<>();
		for (FileObject file : this) {
			if (filter.test(file))
				result.add(file);
			else {
				FileObject overridden = file.overriddenUpdateSites.get(name);
				if (overridden != null)
					result.add(overridden);
			}
		}
		return result;
	}

	public Iterable<FileObject> managedFiles() {
		return filter(is(Status.LOCAL_ONLY).negate());
	}

	public Iterable<FileObject> localOnly() {
		return filter(is(Status.LOCAL_ONLY));
	}

	public Iterable<FileObject> shownByDefault() {
		/*
		 * Let's not show the NOT_INSTALLED ones, as the user chose not
		 * to have them.
		 */
		final Status[] oneOf =
			{ Status.UPDATEABLE, Status.NEW, Status.OBSOLETE,
				Status.OBSOLETE_MODIFIED };
		return filter(oneOf(oneOf)
			.or(oneOf(Action.INSTALL, Action.UPDATE, Action.UNINSTALL)));
	}

	public Iterable<FileObject> uploadable() {
		return uploadable(false);
	}

	/**
	 * Gets the list of uploadable files.
	 * 
	 * @param assumeModified true if we want the potentially uploadable files if
	 *          they (or their metadata) were to be changed.
	 * @return the list of uploadable files
	 */
	public Iterable<FileObject> uploadable(final boolean assumeModified) {
		return filter(file -> file.isUploadable(this, assumeModified));
	}

	public Iterable<FileObject> changes() {
		return filter(FileObject::actionSpecified);
	}

	public static Iterable<FileObject> filter(final Predicate<FileObject> filter,
		final Iterable<FileObject> files)
	{
		return () -> StreamSupport.stream(files.spliterator(), false) //
			.filter(filter).iterator();
	}

	public static Iterable<FileObject> filter(final String search,
		final Iterable<FileObject> files)
	{
		final String keyword = search.trim().toLowerCase();
		return filter(file -> //
			file.getFilename().trim().toLowerCase().contains(keyword), files);
	}

	/**
	 * Whether a file belongs to the platform being updated.
	 * <p>
	 * Instance-level, unlike the other predicate factories: a developer with an
	 * uploadable site is working on every platform at once, so the question does
	 * not apply.
	 * </p>
	 */
	Predicate<FileObject> doesPlatformMatch() {
		if (hasUploadableSites()) return file -> true;
		return file -> file.isActivePlatform(this);
	}

	public static Predicate<FileObject> is(final Action action) {
		return file -> file.getAction() == action;
	}

	public static Predicate<FileObject> oneOf(final Action... actions) {
		final Set<Action> oneOf = EnumSet.noneOf(Action.class);
		Collections.addAll(oneOf, actions);
		return file -> oneOf.contains(file.getAction());
	}

	public static Predicate<FileObject> is(final Status status) {
		return file -> file.getStatus() == status;
	}

	public static Predicate<FileObject> oneOf(final Status... states) {
		final Set<Status> oneOf = EnumSet.noneOf(Status.class);
		Collections.addAll(oneOf, states);
		return file -> oneOf.contains(file.getStatus());
	}

	public static Predicate<FileObject> isUpdateSite(final String updateSite) {
		// NB: file.updateSite is null for local-only files.
		return file -> file.getUpdateSite() != null &&
			file.getUpdateSite().equals(updateSite);
	}

	public Iterable<FileObject> filter(final Predicate<FileObject> filter) {
		return filter(filter, this);
	}

	FileObject
		getFileFromDigest(final String filename, final String digest)
	{
		for (final FileObject file : this)
			if (file.getFilename().equals(filename) &&
				file.getChecksum().equals(digest)) return file;
		return null;
	}

	Iterable<String> analyzeDependencies(final FileObject file) {
		try {
			if (dependencyAnalyzer == null) dependencyAnalyzer =
				new DependencyAnalyzer(appRoot);
			return dependencyAnalyzer.getDependencies(appRoot, file);
		}
		catch (final IOException e) {
			log.error(e);
			return null;
		}
	}

	public void updateDependencies(final FileObject file) {
		final Iterable<String> dependencies = analyzeDependencies(file);
		if (dependencies == null) return;
		for (final String dependency : dependencies)
			file.addDependency(dependency, prefix(dependency));
	}

	public boolean has(final Predicate<FileObject> filter) {
		for (final FileObject file : this)
			if (filter.test(file)) return true;
		return false;
	}

	public boolean hasChanges() {
		return changes().iterator().hasNext();
	}

	public boolean hasUploadOrRemove() {
		return has(oneOf(Action.UPLOAD, Action.REMOVE));
	}

	/**
	 * @return True essentially if any files differ from the update site (locally modified or out of date).
	 */
	public boolean hasForcableUpdates() {
		for (final FileObject file : updateable(true))
			if (!file.isUpdateable(false)) return true;
		return false;
	}

	/**
	 * @param evenForcedOnes If false, only look at updateable items with a known checksum.
	 *                       If true, this will also include things like locally modified files.
	 * @return An iterable over any updateable items.
	 */
	public Iterable<FileObject> updateable(final boolean evenForcedOnes) {
		return filter(file -> file.isUpdateable(evenForcedOnes) &&
			file.isActivePlatform(this));
	}

	public void markForUpdate(final boolean evenForcedUpdates) {
		for (final FileObject file : updateable(evenForcedUpdates)) {
			file.setFirstValidAction(this, Action.UPDATE,
				Action.UNINSTALL, Action.INSTALL);
		}
	}

	public String getURL(final FileObject file) {
		final String siteName = file.getUpdateSite();
		assert (siteName != null && !siteName.equals(""));
		final UpdateSite site = getUpdateSite(siteName, false);
		if (site == null) return null;
		return sourceURL(site) + file.getFilename().replace(" ", "%20") + "-" +
			file.getTimestamp();
	}

	public static class DependencyMap extends
		HashMap<FileObject, FilesCollection>
	{

		// returns true when the map did not have the dependency before
		public boolean
			add(final FileObject dependency, final FileObject dependencee)
		{
			if (containsKey(dependency)) {
				get(dependency).add(dependencee);
				return false;
			}
			final FilesCollection list = new FilesCollection(null);
			list.add(dependencee);
			put(dependency, list);
			return true;
		}
	}

	void addDependencies(final FileObject file, final DependencyMap map,
		final boolean overriding)
	{
		for (final Dependency dependency : file.getDependencies()) {
			final FileObject other = get(dependency.filename);
			if (other == null || overriding != dependency.overrides ||
				!other.isActivePlatform(this)) continue;
			if (other.isObsolete() && other.willNotBeInstalled()) {
				log.debug("Ignoring obsolete dependency " + dependency.filename
						+ " of " + file.getFilename());
				continue;
			}
			if (dependency.overrides) {
				if (other.willNotBeInstalled()) continue;
			}
			else if (other.willBeUpToDate()) continue;
			if (!map.add(other, file)) continue;
			// overriding dependencies are not recursive
			if (!overriding) addDependencies(other, map, overriding);
		}
	}

	/**
	 * Gets a map listing all the dependencees of files to be installed or
	 * updated.
	 * 
	 * @param overridingOnes
	 *            whether to include files that override a particular dependency
	 * @return the map
	 */
	public DependencyMap getDependencies(final boolean overridingOnes) {
		return getDependencies(toInstallOrUpdate(), overridingOnes);
	}

	/**
	 * Gets a map listing all the dependencees of the specified files.
	 * 
	 * @param files
	 *            the dependencies
	 * @param overridingOnes
	 *            whether to include files that override a particular dependency
	 * @return the map
	 */
	public DependencyMap getDependencies(final Iterable<FileObject> files, final boolean overridingOnes) {
		final DependencyMap result = new DependencyMap();
		for (final FileObject file : files)
			addDependencies(file, result, overridingOnes);
		return result;
	}

	public void sort() {
		// first letters in this order: 'C', 'I', 'f', 'p', 'j', 's', 'i', 'm', 'l,
		// 'r'
		final ArrayList<FileObject> files = new ArrayList<>();
		for (final FileObject file : this) {
			files.add(file);
		}
		Collections.sort(files, new Comparator<FileObject>() {

			@Override
			public int compare(final FileObject a, final FileObject b) {
				final int result = firstChar(a) - firstChar(b);
				return result != 0 ? result : a.getFilename().compareTo(b.getFilename());
			}

			int firstChar(final FileObject file) {
				final char c = file.getFilename().charAt(0);
				final int index = "CIfpjsim".indexOf(c);
				return index < 0 ? 0x200 + c : index;
			}
		});
		byFilename.clear();
		for (final FileObject file : files) {
			byFilename.put(file.getFilename(), file);
		}
	}

	String checkForCircularDependency(final FileObject file,
		final Set<FileObject> seen, final String updateSite)
	{
		if (seen.contains(file)) return "";
		final String result =
			checkForCircularDependency(file, seen, new HashSet<FileObject>(), updateSite);
		if (result == null) return "";

		// Display only the circular dependency
		final int last = result.lastIndexOf(' ');
		final int off = result.lastIndexOf(result.substring(last), last - 1);
		return "Circular dependency detected: " + result.substring(off + 1) + "\n";
	}

	String checkForCircularDependency(final FileObject file,
		final Set<FileObject> seen, final Set<FileObject> chain, final String updateSite)
	{
		if (seen.contains(file)) return null;
		for (final String dependency : file.dependencies.keySet()) {
			final FileObject dep = get(dependency);
			if (dep == null) continue;
			if (updateSite != null && !updateSite.equals(dep.getUpdateSite())) continue;
			if (chain.contains(dep)) return " " + dependency;
			chain.add(dep);
			final String result = checkForCircularDependency(dep, seen, chain, updateSite);
			seen.add(dep);
			if (result != null) return " " + dependency + " ->" + result;
			chain.remove(dep);
		}
		return null;
	}

	/* returns null if consistent, error string when not */
	public String checkConsistency() {
		final Collection<String> uploadSiteNames = getSiteNamesToUpload();
		final String uploadSiteName = uploadSiteNames.isEmpty() ? null :
			uploadSiteNames.iterator().next();
		final StringBuilder result = new StringBuilder();
		final Set<FileObject> circularChecked = new HashSet<>();
		for (final FileObject file : this) {
			if (uploadSiteName != null && !uploadSiteName.equals(file.getUpdateSite()) || file.getAction() == Action.REMOVE) {
				continue;
			}
			result.append(checkForCircularDependency(file, circularChecked, uploadSiteName));
			// only non-obsolete components can have dependencies
			final Set<String> deps = file.dependencies.keySet();
			if (deps.size() > 0 && file.isObsolete() && file.getAction() != Action.UPLOAD) {
				result.append("Obsolete file " + file + " has dependencies: " + UpdaterUtil.join(", ", deps) + "!\n");
			}
			for (final String dependency : deps) {
				final FileObject dep = get(dependency);
				if (dep == null || dep.getCurrentVersion() == null) result.append("The file " +
					file + " has the obsolete/local-only " + "dependency " + dependency +
					"!\n");
			}
		}
		return result.length() > 0 ? result.toString() : null;
	}

	public File prefix(final FileObject file) {
		return prefix(file.getFilename());
	}

	public File prefix(final String path) {
		final File file = new File(path);
		if (file.isAbsolute()) return file;
		assert (appRoot != null);
		return new File(appRoot, path);
	}

	public File prefixUpdate(final String path) {
		return prefix("update/" + path);
	}

	public boolean fileExists(final String filename) {
		return prefix(filename).exists();
	}

	@Override
	public String toString() {
		return UpdaterUtil.join(", ", this);
	}

	/**
	 * Records that a conflict involving the given file has been accepted, and
	 * must not be reported again for this collection.
	 */
	public void ignoreConflict(final FileObject file) {
		ignoredConflicts.add(file);
	}

	// -- Collection of files --

	public void add(final FileObject file) {
		byFilename.put(file.getFilename(true), file);
	}

	public FileObject get(final String filename) {
		return byFilename.get(FileObject.getFilename(filename, true));
	}

	public FileObject remove(final FileObject file) {
		return byFilename.remove(file.getFilename(true));
	}

	public FileObject remove(final String filename) {
		return byFilename.remove(FileObject.getFilename(filename, true));
	}

	public boolean containsKey(final String filename) {
		return byFilename.containsKey(filename);
	}

	public Collection<FileObject> values() {
		return Collections.unmodifiableCollection(byFilename.values());
	}

	public int size() {
		return byFilename.size();
	}

	public boolean isEmpty() {
		return byFilename.isEmpty();
	}

	public void clear() {
		byFilename.clear();
	}

	@Override
	public Iterator<FileObject> iterator() {
		return values().iterator();
	}

	public void tryLoadingCollection() throws ParserConfigurationException, SAXException {
		try {
			read();
		}
		catch (final FileNotFoundException e) {
			if (prefix("plugins/Fiji_Updater.jar").exists()) {
				// make sure that the Fiji update site is enabled
				UpdateSite fiji = getUpdateSite("Fiji", true);
				if (fiji == null) {
					addUpdateSite("Fiji", "https://update.fiji.sc/", null, null, 0);
				}
			}
		}
		catch (final IOException e) { /* ignore */ }
	}

	public String reloadCollectionAndChecksum(final Progress progress) {
		// clear the files
		clear();

		final XMLFileDownloader downloader = new XMLFileDownloader(this);
		downloader.addProgress(progress);
		try {
			downloader.start(false);
		} catch (final UpdateCanceledException e) {
			downloader.done();
			throw e;
		}
		new Checksummer(this, progress).updateFromLocal();

		// When upstream fixed dependencies, heed them
		for (final FileObject file : upToDate()) {
			for (final FileObject dependency : file.getFileDependencies(this, false)) {
				if (!dependency.actionSpecified() &&
					dependency.getStatus() == Status.NOT_INSTALLED &&
					dependency.isActivePlatform(this))
				{
					dependency.setAction(this, Action.INSTALL);
				}
			}
		}

		return downloader.getWarnings();
	}

	public String downloadIndexAndChecksum(final Progress progress) throws ParserConfigurationException, SAXException {
		tryLoadingCollection();
		return reloadCollectionAndChecksum(progress);
	}

	public List<Conflict> getConflicts() {
		return conflicts;
	}

	/**
	 * Utility method for the Bug Submitter
	 *
	 * @return the list of files known to the Updater, with versions, as a String
	 */
	static String getInstalledVersions(final File ijDirectory, final Progress progress) {
		final StringBuilder sb = new StringBuilder();
		final FilesCollection files = new FilesCollection(ijDirectory);
		try {
			files.read();
		} catch (Exception e) {
			sb.append("Error while reading db.xml.gz: ").append(e.getMessage()).append("\n\n");
		}
		final Checksummer checksummer = new Checksummer(files, progress);
		try {
			checksummer.updateFromLocal();
		} catch (UpdateCanceledException t) {
			return null;
		}

		final Map<String, FileObject.Version> checksums = checksummer.getCachedChecksums();

		sb.append("Activated update sites:\n");
		for (final UpdateSite site : files.getUpdateSites(false)) {
			sb.append(site.getName()).append(": ").append(site.getURL())
					.append(" (last check:").append(site.getTimestamp())
					.append(")\n");
		}
		boolean notUpToDateShown = false;
		for (final Map.Entry<String, FileObject.Version> entry : checksums.entrySet()) {
			String file = entry.getKey();
			if (file.startsWith(":") && file.length() == 41) continue;
			final FileObject fileObject = files.get(file);
			if (fileObject != null && fileObject.getStatus() == Status.INSTALLED) continue;
			if (!notUpToDateShown) {
				sb.append("\nFiles not up-to-date:\n");
				notUpToDateShown = true;
			}
			final FileObject.Version version = entry.getValue();
			String checksum = version.getChecksum();
			if (version.getChecksum() != null && version.getChecksum().length() > 8) {
				final StringBuilder rebuild = new StringBuilder();
				for (final String element : checksum.split(":")) {
					if (rebuild.length() > 0) rebuild.append(":");
					if (element == null || element.length() <= 8) rebuild.append(element);
					else rebuild.append(element.substring(0, 8));
				}
				checksum = rebuild.toString();
			}
			sb.append("  ").append(checksum).append(" ");
			if (fileObject != null) sb.append("(").append(fileObject.getStatus()).append(") ");
			sb.append(version.getTimestamp()).append(" ");
			sb.append(file).append("\n");
		}
		return sb.toString();
	}

	Collection<String> getProtocols(Iterable<FileObject> selected) {
		final Set<String> protocols = new LinkedHashSet<>();
		for (final FileObject file : selected) {
			final UpdateSite site = getUpdateSite(file.getUpdateSite(), false);
			if (site != null) {
				if (site.getHost() == null)
					protocols.add("unknown(" + file.getFilename() + ")");
				else
					protocols.add(site.getUploadProtocol());
			}
		}
		return protocols;
	}

	public String platform() {
		return platform;
	}

	public boolean isActivePlatform(final String platform) {
		return Platforms.matches(activePlatforms, platform);
	}

	public void setActivePlatforms(final String... platforms) {
		activePlatforms.clear();
		for (String platform : platforms) {
			if (platform == null) continue;
			platform = platform.trim();
			if ("all".equals(platform)) {
				activePlatforms.add(this.platform);
				activePlatforms.addAll(Platforms.known());
			} else {
				activePlatforms.add(platform);
			}
		}
	}

	// -- Helper methods --

	private long timestamp() {
		if (appRoot == null) return 0;
		return Timestamps.getTimestamp(prefix(UpdaterUtil.XML_COMPRESSED));
	}

}
