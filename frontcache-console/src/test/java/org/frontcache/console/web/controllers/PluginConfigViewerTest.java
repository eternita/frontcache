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
package org.frontcache.console.web.controllers;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import org.frontcache.console.auth.ConsoleSecurity;
import org.frontcache.console.auth.EdgeScope;
import org.frontcache.console.model.EdgeConfigFile;
import org.frontcache.console.service.FrontcacheService;
import org.junit.Test;
import org.springframework.ui.ModelMap;

import jakarta.servlet.http.HttpServletRequest;

/** A plugin's secrets are asked of the edges only for somebody who may save the file. */
public class PluginConfigViewerTest {

	/** Whether the screen asked the edges for the file itself. */
	private static boolean shown(boolean editing, Object permits) throws Exception {
		boolean[] asked = new boolean[1];
		ConfigFileController controller = new ConfigFileController();
		Field service = ConfigFileController.class.getDeclaredField("frontcacheService");
		service.setAccessible(true);
		service.set(controller, new FrontcacheService() {
			@Override
			public boolean isConfigEditingEnabled() {
				return editing;
			}

			@Override
			public Map<String, String> getPluginConfigs(EdgeScope scope) {
				return Map.of("alerts", "alerts.conf");
			}

			@Override
			public List<EdgeConfigFile> getPluginConfigFiles(EdgeScope scope, String pluginId, boolean mayWrite) {
				asked[0] = mayWrite;
				return List.of();
			}

			@Override
			public Map<String, org.frontcache.console.model.EdgeKey> edgeKeys(EdgeScope scope) {
				return Map.of();
			}
		});
		HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(PluginConfigViewerTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> "getAttribute".equals(method.getName())
						&& ConsoleSecurity.PERMITS_REQUEST_ATTRIBUTE.equals(args[0]) ? permits : null);
		assertEquals("config_file", controller.pluginConfigs(new ModelMap(), request, null));
		return asked[0];
	}

	@Test
	public void onlyWhoMaySaveIsShownTheFile() throws Exception {
		assertEquals(true, shown(true, Map.of("config.write", true)));
		assertEquals("a viewer", false, shown(true, Map.of("config.write", false)));
		assertEquals("config-editing = false", false, shown(false, Map.of("config.write", true)));
		assertEquals("a request nobody was asked about", false, shown(true, null));
	}
}
