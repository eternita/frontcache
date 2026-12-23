/*
 * Copyright 2018 Eternita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.frontcache.io;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import org.frontcache.FCConfig;
import org.frontcache.FrontCacheEngine;
import org.frontcache.bots.BotClassifier;
import org.frontcache.plugin.host.FrontcachePlugins;
import org.frontcache.resilience.FcResilienceReload;
import org.frontcache.resilience.fr.FallbackResolverFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What {@code set-config} actually does, with no HttpServletRequest in sight.
 *
 * Separate from {@link FrontCacheIOServlet} so it can be tested for what matters here - the gates,
 * the allowlist, the normalization, the conflict check, the backup, the atomic replace - without
 * standing up a servlet container and a live {@code FrontCacheEngine}. The servlet keeps only the
 * parameter extraction.
 */
public class ConfigWriteAction {

	private static final Logger logger = LoggerFactory.getLogger(ConfigWriteAction.class);

	/**
	 * Property that turns runtime config writes off for this node.
	 *
	 * Not paranoia: a fleet whose conf/ is deployed from git, Ansible or a container image must not be
	 * editable from a web UI, because the next deployment silently reverts the edit and the drift is
	 * invisible until then. An operator in that position needs one property, not a policy.
	 */
	public static final String CONFIG_WRITE_PROPERTY = "front-cache.management.config-write";

	/** Applies a written file to the running node. A seam, so a test can write without a live engine. */
	interface Applier {
		/** @return warnings worth reporting; throws when the file was written but could not be applied */
		List<String> apply(ConfigFile configFile);
	}

	/**
	 * The {@code file} id of a plugin's config: {@code plugin:<id>}. The file it writes is the one the plugin's
	 * manifest names - read from the loaded manifest, never from the caller - so the allowlist is still closed: the
	 * five core files, and the config of each plugin this node loaded.
	 */
	public static final String PLUGIN_PREFIX = "plugin:";

	/** What one write is about: the file, how it is validated, how it is applied. */
	private record Target(String fileName, Function<String, List<String>> validator, Supplier<List<String>> applier) {
	}

	private ConfigWriteAction() { }

	/**
	 * Writes one config file and applies it.
	 *
	 * <h2>The order of the steps is the contract</h2>
	 *
	 * Gate, resolve, normalize, validate, compare, back up, write, apply. Everything that can refuse
	 * the write happens before anything is written, so a refusal never leaves a half-applied change -
	 * and validation runs before the conflict check so an operator with both a stale tab and a syntax
	 * error is told about both.
	 *
	 * @param authorizedToWrite the caller's verdict from {@code ApiKey.isAuthorizedToWrite} - passed in
	 *                          rather than read here, because this class has no request to read it from
	 */
	public static SetConfigActionResponse perform(String fileId, String content, String baseHash,
			boolean apply, boolean authorizedToWrite)
	{
		return perform(fileId, content, baseHash, apply, authorizedToWrite, LIVE_APPLIER);
	}

	static SetConfigActionResponse perform(String fileId, String content, String baseHash,
			boolean apply, boolean authorizedToWrite, Applier applier)
	{
		SetConfigActionResponse aResponse = new SetConfigActionResponse();

		// Stricter than the API-key check the servlet already ran: that one lets an un-keyed node
		// through. See ApiKey.isAuthorizedToWrite for why a write must not be what that state enables.
		if (!authorizedToWrite)
		{
			aResponse.refuse("config writes require a configured front-cache.api-key on this node"
					+ " - an un-keyed node is readable but not writable");
			return aResponse;
		}

		if (!Boolean.parseBoolean(FCConfig.getProperty(CONFIG_WRITE_PROPERTY, "true")))
		{
			aResponse.refuse("config writes are disabled on this node (" + CONFIG_WRITE_PROPERTY + "=false)");
			return aResponse;
		}

		Target target = target(fileId, applier);
		if (null == target)
		{
			aResponse.refuse("unknown 'file' - expected one of " + ConfigFile.ids() + ", or " + PLUGIN_PREFIX
					+ "<id> for a loaded plugin with a config");
			return aResponse;
		}
		String fileName = target.fileName();
		aResponse.setFile(fileName);

		if (null == content)
		{
			aResponse.refuse("'content' is required - the whole file, not a patch");
			return aResponse;
		}
		String normalized = ConfigFileStore.normalize(content);

		File file = FCConfig.getWritableConfigFile(fileName);
		if (null == file)
		{
			// Not a fallback situation: FCConfig.getConfigInputStream reads the classpath too, so the
			// file the console is DISPLAYING may not be a file on disk at all. There is then nothing to
			// write, and inventing a location is worse than saying so.
			aResponse.refuse("this node has no FRONTCACHE_HOME/conf directory on disk, so there is no"
					+ " file to write - its configuration comes from the classpath");
			return aResponse;
		}

		// before the validator: it may accept a marker where it checks little, and the write would then replace a credential
		List<String> markers = ConfigRedaction.markerErrors(normalized);
		if (!markers.isEmpty())
		{
			aResponse.setValidationErrors(markers);
			aResponse.refuse(fileName + " was NOT written - it is a masked view of the file, and holds "
					+ ConfigRedaction.MARKER + " where the file holds a value");
			return aResponse;
		}

		List<String> validationErrors = target.validator().apply(normalized);
		if (!validationErrors.isEmpty())
		{
			aResponse.setValidationErrors(validationErrors);
			aResponse.refuse(fileName + " was NOT written - " + validationErrors.size()
					+ ((null == ConfigFile.byId(fileId)) ? " reason(s) the plugin refuses it" : " line(s) cannot be used"));
			return aResponse;
		}

		try {
			String onDisk = ConfigFileStore.readOnDisk(file);

			// Optimistic concurrency. An absent baseHash means the caller could not compute one (see
			// fc-config-editor.js: crypto.subtle is undefined on a plain-http non-loopback page), so the
			// check is skipped rather than the save refused - and the response says which happened.
			if (null != baseHash && 0 < baseHash.trim().length())
			{
				if (!baseHash.trim().equalsIgnoreCase(ConfigFileStore.hash(onDisk)))
				{
					aResponse.setCurrentContent(onDisk);
					aResponse.refuse(fileName + " changed on this node since it was read"
							+ " - nothing was written. The current content is in 'currentContent'.");
					return aResponse;
				}
			} else {
				aResponse.addWarning("saved without a concurrency check - no 'baseHash' was sent, so a"
						+ " change made on this node since the file was read would have been overwritten");
			}

			boolean created = !file.exists();

			if (normalized.equals(onDisk))
			{
				// Nothing to write, but the apply below still runs: "save with no edit" is how an
				// operator re-applies a file they edited on the box by hand, and refusing it here would
				// make that a restart.
				aResponse.addWarning("the content is identical to what is on disk - nothing was written");
			} else {
				aResponse.setBackupFile(ConfigFileStore.backup(file));
				ConfigFileStore.write(file, normalized);
				aResponse.setWritten(true);
			}

			if (created)
				aResponse.addWarning("conf/" + fileName + " did not exist and was created"
						+ " - if this node was using a bundled default of the same name, this file now"
						+ " shadows it");

			logger.info("set-config wrote conf/" + fileName + " ("
					+ normalized.getBytes(StandardCharsets.UTF_8).length + " bytes, written="
					+ aResponse.isWritten() + ", backup=" + aResponse.getBackupFile() + ")");

		} catch (Exception e) {
			logger.error("Can't write conf/" + fileName, e);
			aResponse.refuse("can't write conf/" + fileName + " - " + e.getMessage());
			return aResponse;
		}

		if (!apply)
		{
			aResponse.addWarning("written but NOT applied (apply=false) - the running node still has the"
					+ " previous configuration until it is reloaded");
			return aResponse;
		}

		try {
			aResponse.getWarnings().addAll(target.applier().get());
			aResponse.setApplied(true);

		} catch (Exception e) {
			logger.error("conf/" + fileName + " was written but could not be applied", e);
			// NOT a refusal: the file IS written, and saying otherwise would send the operator looking
			// for a change that is on disk. The status stays OK with applied=false, which is a state the
			// response models on purpose.
			aResponse.addWarning("written, but applying it failed (" + e.getMessage()
					+ ") - the running node still has the previous configuration");
		}

		return aResponse;
	}

	/** @return the write's target, or null when {@code fileId} names none of ours */
	private static Target target(String fileId, Applier applier)
	{
		ConfigFile configFile = ConfigFile.byId(fileId);
		if (null != configFile)
			return new Target(configFile.getFileName(),
					content -> ConfigFileValidator.validate(configFile, content),
					() -> applier.apply(configFile));

		if (null == fileId || !fileId.trim().startsWith(PLUGIN_PREFIX))
			return null;
		String pluginId = fileId.trim().substring(PLUGIN_PREFIX.length());
		String fileName = FrontcachePlugins.configFile(pluginId);
		if (null == fileName)
			return null;
		return new Target(fileName,
				content -> FrontcachePlugins.validateConfig(pluginId, content),
				() -> applyPluginConfig(pluginId));
	}

	/** {@code reload-plugin-config}, as the apply step of a write: a refusal is a write that was not applied. */
	private static List<String> applyPluginConfig(String pluginId)
	{
		FrontcachePlugins.ConfigReload reload = FrontcachePlugins.reloadConfig(pluginId);
		if (!reload.ok())
			throw new IllegalStateException(String.join("; ", reload.errors()));
		return List.of("plugin '" + pluginId + "' is " + reload.state() + " on the new config");
	}

	/**
	 * Reloads whichever subsystem owns the file just written.
	 *
	 * Deliberately calling the same code the standalone reload actions call, rather than repeating it:
	 * two ways to apply one file is how the apply-on-save path and the reload action drift apart, and
	 * the drift would only show up as "the file says X and the node does Y".
	 */
	static final Applier LIVE_APPLIER = new Applier() {

		@Override
		public List<String> apply(ConfigFile configFile) {

			List<String> warnings = new java.util.ArrayList<String>();

			switch (configFile)
			{
			case BOTS:
				BotClassifier.reload();
				break;

			case GUARD_RULES:
				FrontCacheEngine.getFrontCache().getGuardRuleEngine().reload();
				break;

			case FALLBACKS:
				FallbackResolverFactory.destroy();
				FallbackResolverFactory.init(FrontCacheEngine.getFrontCache().getFcHttpClient());
				break;

			case DYNAMIC_URLS:
				warnings.add(FCConfig.reloadDynamicURLs() + " dynamic URL pattern(s) are now active");
				break;

			case RESILIENCE:
				warnings.addAll(FcResilienceReload.reload().warnings());
				break;
			}

			return warnings;
		}
	};
}
