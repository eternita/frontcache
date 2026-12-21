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
package org.frontcache.management;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.frontcache.core.ApiKey;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetKeyInfoActionResponse;
import org.frontcache.io.GetManagementKeysActionResponse;
import org.frontcache.io.ManagementKeyEntry;
import org.frontcache.io.ReloadManagementKeysActionResponse;
import org.frontcache.plugin.host.CoreEvents;

/**
 * The three management-key actions' answers (2.17.0): {@code get-key-info}, {@code get-management-keys},
 * {@code reload-management-keys}. Never a key or a hash - names, scopes, dates, times, fingerprints.
 */
public final class ManagementKeysReport {

	private ManagementKeysReport() {
	}

	/** {@code get-key-info}: the key the call was made with. */
	public static GetKeyInfoActionResponse keyInfo(ManagementGate.Decision decision) {
		GetKeyInfoActionResponse response = new GetKeyInfoActionResponse();
		KeyGrant grant = decision.grant();
		response.setKeyed(ManagementGate.Outcome.OPEN != decision.outcome());
		if (null != grant)
		{
			response.setName(grant.name());
			response.setScopes(ids(grant));
			response.setViaPrevious(grant.viaPrevious());
		}
		return response;
	}

	/** {@code get-management-keys}: every key in force and the file's state. */
	public static GetManagementKeysActionResponse managementKeys() {
		ManagementKeys keys = ManagementKeys.get();
		ManagementKeys.FileState file = keys.fileState();
		LocalDate today = LocalDate.now(ZoneOffset.UTC);

		GetManagementKeysActionResponse response = new GetManagementKeysActionResponse();
		response.setKeyed(ApiKey.isConfigured());
		List<ManagementKeyEntry> entries = new ArrayList<>();

		if (!ApiKey.configured().isEmpty())
		{
			ManagementKeyEntry master = new ManagementKeyEntry();
			master.setName(KeyGrant.MASTER);
			master.setMaster(true);
			master.setScopes(List.of(ManagementScope.ALL.id()));
			master.setPrevious(!ApiKey.previous().isEmpty());
			usage(master, keys.usageOf(KeyGrant.MASTER));
			entries.add(master);
		}

		for (ManagementKey key : keys.keys())
		{
			ManagementKeyEntry entry = new ManagementKeyEntry();
			entry.setName(key.name());
			entry.setScopes(ids(key.scopes()));
			entry.setFingerprint(key.fingerprint());
			entry.setExpires(null == key.expires() ? null : key.expires().toString());
			entry.setExpired(!key.isValidOn(today));
			entry.setPrevious(null != key.previous());
			if (null != key.previous())
			{
				entry.setPreviousUntil(key.until().toString());
				entry.setPreviousEnded(!key.isPreviousValidOn(today));
				entry.setPreviousFingerprint(key.previousFingerprint());
			}
			usage(entry, keys.usageOf(key.name()));
			entries.add(entry);
		}
		response.setKeys(entries);

		response.setFileState(file.state());
		response.setLoadedAt(file.loadedAt());
		response.setSha256(file.sha256());
		response.setErrors(file.errors());
		response.setRefusedAt(file.refusedAt());
		return response;
	}

	/** {@code reload-management-keys}: reads the file now. */
	public static ReloadManagementKeysActionResponse reload() {
		ManagementKeys keys = ManagementKeys.get();
		ManagementKeys.FileState file = keys.reload();

		ReloadManagementKeysActionResponse response = new ReloadManagementKeysActionResponse();
		boolean refused = ManagementKeys.FileState.REFUSED.equals(file.state());
		response.setApplied(!refused);
		response.setFileState(file.state());
		response.setKeys(keys.keys().size());
		response.setErrors(file.errors());
		if (refused)
		{
			response.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			response.setErrorDescription("conf/" + ManagementKeysFile.FILE_NAME + " is refused - the keys loaded"
					+ " before stay in force");
		}
		CoreEvents.configReloaded(ManagementKeysFile.FILE_NAME, !refused, refused ? -1 : keys.keys().size(),
				file.errors());
		return response;
	}

	private static void usage(ManagementKeyEntry entry, ManagementKeys.Usage usage) {
		if (null == usage)
			return;
		entry.setLastUsed(usage.lastUsed());
		entry.setPreviousLastUsed(usage.previousLastUsed());
		entry.setLastAddress(usage.lastAddress());
	}

	private static List<String> ids(KeyGrant grant) {
		return ids(grant.scopes());
	}

	private static List<String> ids(java.util.Set<ManagementScope> scopes) {
		List<String> ids = new ArrayList<>();
		for (ManagementScope scope : ManagementScope.values())
			if (scopes.contains(scope))
				ids.add(scope.id());
		return ids;
	}
}
