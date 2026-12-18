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
package org.frontcache.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.bots.BotRule;
import org.frontcache.bots.BotRuleParser;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.ratelimit.GuardPaceRegistry;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@code guard-lookup}'s address half (2.17.0): the lists holding an address and who wrote the entry, the
 * rules naming it, every bucket read for it without writing, and the trusted-proxy flag.
 */
public class GuardLookupTest {

	private static final String ADDRESS = "203.0.113.7";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;
	private File conf;

	@Before
	public void setUp() throws IOException {
		FCConfig.getProperty("front-cache.id"); // FCConfig reads its properties once
		FCConfig.setProperty("front-cache.guard-rules.enabled", "true");
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		File home = folder.newFolder("home");
		conf = new File(home, "conf");
		new File(conf, "lists").mkdirs();
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		GuardRateLimiterRegistry.reset();
		GuardPaceRegistry.reset();
		LiveLists.clear();
	}

	@After
	public void tearDown() {
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
		ClientIpResolver.reload();
		GuardRateLimiterRegistry.reset();
		GuardPaceRegistry.reset();
		LiveLists.clear();
	}

	private void write(String name, String... lines) throws IOException {
		Files.writeString(new File(conf, name).toPath(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
	}

	private GuardRuleEngine engine(String... rules) throws IOException {
		write("guard-rules.conf", rules);
		return new GuardRuleEngine(4096);
	}

	private static RequestContext request(String address, Map<String, String> headers) {
		RequestContext context = new RequestContext();
		context.setFrontCacheProtocol("https");
		context.setFrontCacheHost("www.example-site.com");
		context.setRequestURI("/en/page.htm");
		context.setRequestQueryString("");
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(GuardLookupTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return address;
					case "getHeader":
						return headers.get(((String) args[0]).toLowerCase());
					case "getHeaders":
						return Collections.enumeration(List.<String>of());
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		return context;
	}

	private GuardLookup.AddressFacts facts(GuardRuleEngine engine, List<BotRule> bots, String address) {
		return GuardLookup.facts(address, engine.getRules(), bots, new File(conf, "lists"),
				ClientIpResolver.getInstance());
	}

	private static GuardLookup.Bucket bucket(GuardLookup.AddressFacts facts, String name) {
		for (GuardLookup.Bucket bucket : facts.buckets())
			if (name.equals(bucket.bucket()))
				return bucket;
		throw new AssertionError("no bucket " + name + " in " + facts.buckets());
	}

	// ---- the query --------------------------------------------------------------------------------------------------

	@Test
	public void anAddressIsCanonicalAndABlockOrANameIsNone() {
		assertEquals(ADDRESS, GuardLookup.canonical(" 203.0.113.7 "));
		assertEquals("2001:db8:0:0:0:0:0:1", GuardLookup.canonical("2001:DB8::1"));
		assertEquals("2001:db8:0:0:0:0:0:1", GuardLookup.canonical("[2001:db8::1]"));
		assertNull(GuardLookup.canonical("203.0.113.0/24"));
		assertNull(GuardLookup.canonical("www.example.com"));
		assertNull(GuardLookup.canonical(null));
	}

	@Test
	public void aRequestIdIsSearchedOnlyInTheShapeANodeMakesIt() {
		assertTrue(GuardLookup.isRequestId("8e1c4b0a-5b3d-4c1e-9a8f-2d6b7c4e1f00"));
		assertFalse(GuardLookup.isRequestId("<script>"));
		assertFalse(GuardLookup.isRequestId("x".repeat(65)));
		assertFalse(GuardLookup.isRequestId(""));
	}

	// ---- lists ------------------------------------------------------------------------------------------------------

	@Test
	public void aListHoldingTheAddressNamesItsOwnerTheEntryAndTheCommentAboveIt() throws IOException {
		write("lists/banned.txt",
				"# managed by plugin defence",
				"# Written by the defense plugin",
				"# until 2026-12-18T15:00:00Z - listed-ratelimit (ban 2)",
				"203.0.113.0/24",
				"# until 2026-12-18T15:00:00Z - honeypot",
				"198.51.100.9");
		write("lists/office.txt", "# our office", ADDRESS);
		write("lists/other.txt", "192.0.2.1");
		GuardRuleEngine engine = engine("listed | client-ip:@lists/banned.txt | reject:403");

		GuardLookup.AddressFacts facts = facts(engine, List.of(), ADDRESS);
		assertEquals(2, facts.lists().size());

		GuardLookup.ListHit banned = facts.lists().get(0);
		assertEquals("lists/banned.txt", banned.list());
		assertEquals("plugin:defence", banned.owner());
		assertEquals(List.of("listed"), banned.readBy());
		assertEquals(List.of(new GuardLookup.ListEntry("203.0.113.0/24",
				"# until 2026-12-18T15:00:00Z - listed-ratelimit (ban 2)")), banned.entries());
		assertFalse(banned.truncated());

		GuardLookup.ListHit office = facts.lists().get(1);
		assertEquals("an operator's file is never taken for a plugin's", GuardLookup.OWNER_OPERATOR, office.owner());
		assertTrue("a list no rule reads refuses nobody - and says so", office.readBy().isEmpty());
		assertEquals("# our office", office.entries().get(0).comment());
	}

	@Test
	public void noListsDirectoryIsNoList() throws IOException {
		GuardRuleEngine engine = engine("listed | uri~^/x | reject:403");
		assertTrue(GuardLookup.facts(ADDRESS, engine.getRules(), List.of(), null, null).lists().isEmpty());
		assertTrue(GuardLookup.facts(ADDRESS, engine.getRules(), List.of(), new File(conf, "missing"), null).lists()
				.isEmpty());
	}

	// ---- rules naming it --------------------------------------------------------------------------------------------

	@Test
	public void aClientIpPredicateNamingTheAddressIsReportedAsWrittenNegatedOrNot() throws IOException {
		write("lists/partners.txt", "203.0.113.0/28");
		GuardRuleEngine engine = engine(
				"block-net   | client-ip:203.0.113.0/24 ; uri~^/admin | reject:403",
				"not-ours    | !client-ip:203.0.113.0/24 ; uri~^/x | reject:404 | dry-run",
				"partners    | client-ip:@lists/partners.txt | allow",
				"other-net   | client-ip:198.51.100.0/24 | reject:403",
				"by-path     | uri~^/y | reject:403");
		List<BotRule> bots = List.of(BotRuleParser.parse("office | client-ip:203.0.113.7 | guest"));

		List<GuardLookup.NamedBy> named = facts(engine, bots, ADDRESS).namedBy();
		assertEquals(List.of(
				new GuardLookup.NamedBy("block-net", "guard-rules.conf", "client-ip:203.0.113.0/24", false),
				new GuardLookup.NamedBy("not-ours", "guard-rules.conf", "!client-ip:203.0.113.0/24", true),
				new GuardLookup.NamedBy("partners", "guard-rules.conf", "client-ip:@lists/partners.txt", false),
				new GuardLookup.NamedBy("office", "bots.conf", "client-ip:203.0.113.7", false)), named);
	}

	// ---- buckets ----------------------------------------------------------------------------------------------------

	@Test
	public void aBucketIsReadForTheAddressAndTheReadWritesNothing() throws IOException {
		GuardRuleEngine engine = engine("burst | rate:3/1m | reject:429");
		for (int i = 0; i < 2; i++)
			engine.evaluate(request(ADDRESS, Map.of()));

		GuardLookup.Bucket burst = bucket(facts(engine, List.of(), ADDRESS), "burst");
		assertEquals("rate", burst.type());
		assertEquals(List.of("burst"), burst.rules());
		assertEquals("ip", burst.key());
		assertEquals(3, burst.limit());
		assertEquals(60, burst.windowSeconds());
		assertTrue(burst.readable());
		assertEquals(2, burst.count());
		assertFalse(burst.over());
		assertEquals(0, burst.secondsLeft());

		for (int i = 0; i < 5; i++) // looking never counts
			facts(engine, List.of(), ADDRESS);
		assertEquals(2, bucket(facts(engine, List.of(), ADDRESS), "burst").count());
		assertEquals("another address is another slot", 0,
				bucket(facts(engine, List.of(), "198.51.100.9"), "burst").count());

		engine.evaluate(request(ADDRESS, Map.of()));
		GuardLookup.Bucket atLimit = bucket(facts(engine, List.of(), ADDRESS), "burst");
		assertEquals(3, atLimit.count());
		assertTrue("at the limit the next request is refused", atLimit.over());
		assertTrue(0 < atLimit.secondsLeft() && atLimit.secondsLeft() <= 60);
		assertTrue("and the engine does refuse it", engine.evaluate(request(ADDRESS, Map.of())).isTerminal());
		GuardLookup.Bucket over = bucket(facts(engine, List.of(), ADDRESS), "burst");
		assertEquals(4, over.count());
		assertTrue(over.over());
		assertTrue(0 < over.secondsLeft() && over.secondsLeft() <= 60);
	}

	@Test
	public void aPrefixBucketIsReadForTheAddressesNetwork() throws IOException {
		GuardRuleEngine engine = engine("v6-burst | rate:10/1m key=prefix | reject:429");
		engine.evaluate(request("2001:db8:1:2::1", Map.of()));
		engine.evaluate(request("2001:db8:1:2::99", Map.of()));

		GuardLookup.Bucket bucket = bucket(facts(engine, List.of(), GuardLookup.canonical("2001:db8:1:2::5")), "v6-burst");
		assertEquals("one /64, one count", 2, bucket.count());
		assertEquals("prefix", bucket.key());
		assertEquals(0, bucket(facts(engine, List.of(), GuardLookup.canonical("2001:db8:1:3::1")), "v6-burst").count());
	}

	@Test
	public void aKeyNeedingMoreThanTheAddressIsNotReadAndAFallbackKeySaysWhatItCounts() throws IOException {
		GuardRuleEngine engine = engine(
				"by-ua     | rate:10/1m key=ip-ua | reject:429",
				"by-cookie | rate:10/1m key=cookie:sid | reject:429");
		engine.evaluate(request(ADDRESS, Map.of())); // no cookie: counted by the address

		GuardLookup.AddressFacts facts = facts(engine, List.of(), ADDRESS);
		GuardLookup.Bucket byUa = bucket(facts, "by-ua");
		assertFalse(byUa.readable());
		assertEquals(0, byUa.count());
		GuardLookup.Bucket byCookie = bucket(facts, "by-cookie");
		assertTrue(byCookie.readable());
		assertTrue(byCookie.addressFallback());
		assertEquals(1, byCookie.count());
	}

	@Test
	public void twoRulesSharingABucketAreOneBucket() throws IOException {
		GuardRuleEngine engine = engine(
				"api-a | uri~^/api/a ; rate:10/1m bucket=api | reject:429",
				"api-b | uri~^/api/b ; rate:10/1m bucket=api | reject:429");
		GuardLookup.AddressFacts facts = facts(engine, List.of(), ADDRESS);
		assertEquals(1, facts.buckets().size());
		assertEquals(List.of("api-a", "api-b"), facts.buckets().get(0).rules());
	}

	@Test
	public void aPaceSaysWhenTheAddressesTurnIsWithoutTakingIt() throws IOException {
		GuardRuleEngine engine = engine("crawl | uri~^/ | pace:1/1m max-wait=1s");
		GuardLookup.Bucket idle = bucket(facts(engine, List.of(), ADDRESS), "crawl");
		assertEquals("pace", idle.type());
		assertFalse(idle.over());
		assertEquals(0, idle.secondsLeft());

		engine.evaluate(request(ADDRESS, Map.of())); // served now, its next turn a minute away
		GuardLookup.Bucket taken = bucket(facts(engine, List.of(), ADDRESS), "crawl");
		assertTrue("its next turn is a minute away, past max-wait", taken.over());
		assertTrue(55 <= taken.secondsLeft() && taken.secondsLeft() <= 60);
		assertTrue("reading it twice moves nothing",
				taken.secondsLeft() >= bucket(facts(engine, List.of(), ADDRESS), "crawl").secondsLeft() - 1);
	}

	// ---- the resolver -----------------------------------------------------------------------------------------------

	@Test
	public void aTrustedProxyIsSaidToBeOne() throws IOException {
		GuardRuleEngine engine = engine("by-path | uri~^/y | reject:403");
		ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8", "X-Forwarded-For");
		assertTrue(GuardLookup.facts("10.1.2.3", engine.getRules(), List.of(), null, resolver).trustedProxy());
		assertFalse(GuardLookup.facts(ADDRESS, engine.getRules(), List.of(), null, resolver).trustedProxy());
	}
}
