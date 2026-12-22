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
package org.frontedge.mcp.edge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;

public class EdgeListTest {

	@Test
	public void labelsAreHostAndPort() {
		List<Edge> edges = EdgeList.fromEnvironment(Map.of(EdgeList.EDGES,
				" http://10.0.1.5:9080\n http://10.0.1.5:9081/  https://Edge.example.com "));
		assertEquals(List.of("10.0.1.5:9080", "10.0.1.5:9081", "edge.example.com:443"),
				edges.stream().map(Edge::label).toList());
	}

	@Test
	public void theListIsRefusedWhole() {
		refused(null, "is not set");
		refused("  ", "is not set");
		refused("http://a:9080 a:9080", "entry 2");
		refused("http://a:9080 ftp://b", "entry 2");
		refused("http://a:9080 http://A:9080/", "a second time");
		refused("http://a:9080/?x=1", "query");
	}

	@Test
	public void noMessageQuotesAnEntry() {
		assertFalse(refused("http://user:s3cret@a:9080", "carries credentials").contains("s3cret"));
		assertFalse(refused("http://user:s3cret@a:90 80/^", "entry 1").contains("s3cret"));
		assertFalse(refused("http://user:s3cret@a:9080/^", "is not a URL").contains("s3cret"));
	}

	private static String refused(String edges, String reason) {
		String message = assertThrows(IllegalArgumentException.class, () -> EdgeList.fromEnvironment(
				null == edges ? Map.of() : Map.of(EdgeList.EDGES, edges))).getMessage();
		assertTrue(message, message.contains(reason));
		return message;
	}
}
