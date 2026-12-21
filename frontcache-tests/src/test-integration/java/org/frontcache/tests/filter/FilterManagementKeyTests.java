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
package org.frontcache.tests.filter;

import org.frontcache.tests.base.ManagementKeyTests;

/** Named, scoped management keys on the filter node - see {@link ManagementKeyTests}. */
public class FilterManagementKeyTests extends ManagementKeyTests {

	@Override
	public String getFrontCacheBaseURLLocalhost() {
		return getFilterBaseURLLocalhost();
	}

	@Override
	protected String homeName() {
		return "FRONTCACHE_HOME_FILTER";
	}

	/** The filter webapp maps neither /fc-metrics nor the stream (404) - the standalone twin asserts both. */
	@Override
	protected boolean servesMetricsAndStream() {
		return false;
	}
}
