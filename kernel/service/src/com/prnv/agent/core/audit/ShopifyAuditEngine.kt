package com.prnv.agent.core.audit

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Pure Kotlin READ-ONLY Shopify Admin audit engine for Update 6.
 *
 * Strict safety rules:
 * - Off by default; requires explicit Shopify Mode switch + own test store confirmation + approval.
 * - ALL HTTP calls go through [ScopeAuditedHttpClient] (never raw URL.openConnection()).
 * - NO mutating tests ported: NO REST POST resource creates, NO DELETE cleanups,
 *   NO GraphQL mutations, NO metafield write tests.
 * - Cross-store and scope-escalation checks run ONLY between test stores the user owns.
 * - If real customer PII appears in any response, halts immediately and stores NO payload content.
 */
object ShopifyAuditEngine {
    private val storeDomainRegex = Regex("""^[a-z0-9][a-z0-9\-]*\.myshopify\.com$""")
    private val apiVersionRegex = Regex("""^\d{4}-(01|04|07|10)$""")
    private val probedScopeRegex = Regex("""\((read_[a-z0-9_]+|write_[a-z0-9_]+)\)""")
    private val denialKeywords = listOf(
        "access denied", "not authorized", "permission", "unauthorized", "forbidden", "missing scope"
    )

    /** Lists Python Shopify tests intentionally NOT ported under Update 6 read-only rules. */
    val omittedMutatingTests: List<String> = listOf(
        "audit.py: Products POST draft (write_products) + DELETE cleanup — omitted (mutating)",
        "audit.py: Price Rules POST test (write_price_rules) + DELETE cleanup — omitted (mutating)",
        "audit.py: Draft Orders POST test (write_draft_orders) + DELETE cleanup — omitted (mutating)",
        "graphql_tests.py: GQL productCreate / discountCodeBasicCreate / draftOrderCreate mutations + DELETE cleanups — omitted (mutating)",
        "metafield_tests.py: entire module (REST POST /metafields.json, GQL metafieldsSet + deletes) — omitted (mutating)"
    )

    fun normalizeStoreDomain(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.US)
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .trimEnd('.')
        return when {
            cleaned.isEmpty() -> ""
            storeDomainRegex.matches(cleaned) -> cleaned
            !cleaned.contains('.') && Regex("""^[a-z0-9][a-z0-9\-]*$""").matches(cleaned) -> "$cleaned.myshopify.com"
            else -> ""
        }
    }

    fun validApiVersion(raw: String): String =
        raw.trim().takeIf { apiVersionRegex.matches(it) } ?: AuditConstants.DEFAULT_SHOPIFY_API_VERSION

    fun runReadOnlyAudit(
        profile: ProgramProfile,
        creds: ShopifyTestCredentials,
        httpClient: ScopeAuditedHttpClient,
        clock: AuditClock = SystemAuditClock
    ): ShopifyAuditResult {
        if (!profile.shopifyModeEnabled) {
            return ShopifyAuditResult(
                outcomes = emptyList(),
                haltedReason = "Shopify Mode is OFF. Turn it on explicitly to run read-only test-store checks."
            )
        }
        if (!creds.ownTestStoreConfirmed || !creds.hasStoreACreds()) {
            return ShopifyAuditResult(
                outcomes = emptyList(),
                haltedReason = "Shopify test credentials missing or own-test-store confirmation unchecked."
            )
        }
        val storeA = normalizeStoreDomain(creds.storeADomain)
        if (!storeDomainRegex.matches(storeA)) {
            return ShopifyAuditResult(
                outcomes = emptyList(),
                haltedReason = "Invalid Store A domain (expected <handle>.myshopify.com)."
            )
        }
        val secrets = creds.secretValues() + listOf(storeA)
        val ver = validApiVersion(creds.apiVersion)
        val outcomes = mutableListOf<ShopifyCheckOutcome>()
        val startReq = httpClient.requestsSentCount()

        // Acquire short-lived client-credentials token in memory only (never saved or logged).
        val tokenResult = acquireAccessToken(storeA, creds.storeAClientId, creds.storeAClientSecret, httpClient)
        if (tokenResult.first == null) {
            return ShopifyAuditResult(
                outcomes = listOf(
                    ShopifyCheckOutcome(
                        name = "Shopify token acquisition",
                        category = "auth",
                        method = "POST",
                        endpoint = "/admin/oauth/access_token",
                        expectedSafeStatuses = setOf(200),
                        actualStatus = null,
                        status = CheckStatus.INCONCLUSIVE,
                        note = ScopeAuditRedactor.redact(tokenResult.second ?: "Token acquisition failed.", secrets),
                        timestampMs = clock.nowMs()
                    )
                ),
                haltedReason = "Could not acquire access token for Store A.",
                requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
            )
        }
        val token = tokenResult.first!!
        val allSecrets = secrets + token

        // Helper that enforces PII stop-guard immediately on every JSON response.
        fun executeReadOnlyProbe(
            name: String,
            category: String,
            targetStore: String,
            method: String,
            endpoint: String,
            displayEndpoint: String,
            expectedSafeStatuses: Set<Int>,
            gqlQuery: String? = null
        ): Pair<ShopifyCheckOutcome, Boolean> {
            val isGql = gqlQuery != null
            if (gqlQuery != null && ScopeAuditAiPipeline.isGqlMutationOrSubscription(gqlQuery)) {
                return ShopifyCheckOutcome(
                    name, category, method, displayEndpoint, expectedSafeStatuses, null,
                    CheckStatus.INCONCLUSIVE, "Blocked non-read-only GraphQL operation.", clock.nowMs()
                ) to false
            }
            val url = "https://$targetStore$endpoint"
            val headers = LinkedHashMap<String, String>()
            headers["X-Shopify-Access-Token"] = token
            headers["Accept"] = "application/json"
            val body = if (isGql) {
                headers["Content-Type"] = "application/json"
                JSONObject().put("query", gqlQuery).toString()
            } else null

            val resp = httpClient.execute(
                HttpRequestSpec(
                    method = if (isGql) "POST" else "GET",
                    url = url,
                    headers = headers,
                    body = body,
                    followRedirects = false,
                    requireHttps = true,
                    maxBodyBytes = AuditConstants.MAX_SHOPIFY_JSON_BYTES
                )
            )
            return when (resp) {
                is AuditedHttpOutcome.Blocked -> ShopifyCheckOutcome(
                    name, category, method, displayEndpoint, expectedSafeStatuses, null,
                    CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(resp.reason, allSecrets), clock.nowMs()
                ) to false
                is AuditedHttpOutcome.BudgetExceeded -> ShopifyCheckOutcome(
                    name, category, method, displayEndpoint, expectedSafeStatuses, null,
                    CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(resp.reason, allSecrets), clock.nowMs()
                ) to false
                is AuditedHttpOutcome.Failure -> ShopifyCheckOutcome(
                    name, category, method, displayEndpoint, expectedSafeStatuses, null,
                    CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(resp.reason, allSecrets), clock.nowMs()
                ) to false
                is AuditedHttpOutcome.Ok -> {
                    // IMMEDIATE REAL CUSTOMER DATA STOP GUARD — do NOT store response contents.
                    if (ScopeAuditRedactor.containsCustomerPii(resp.body)) {
                        return ShopifyCheckOutcome(
                            name, category, method, displayEndpoint, expectedSafeStatuses, resp.statusCode,
                            CheckStatus.SUSPICIOUS,
                            "HALTED: potential customer PII detected in response; payload discarded and not stored.",
                            clock.nowMs()
                        ) to true
                    }
                    val parsed = runCatching { JSONObject(resp.body) }.getOrNull()
                    val status = classifyShopifyStatus(resp.statusCode, parsed, expectedSafeStatuses, isGql)
                    val schemaNote = if (resp.statusCode == 200 && parsed != null) {
                        val desc = describePayload(parsed)
                        "keys=${desc.topKeys.joinToString(",")}; counts=${desc.itemCounts}"
                    } else "HTTP ${resp.statusCode}"
                    ShopifyCheckOutcome(
                        name, category, method, displayEndpoint, expectedSafeStatuses, resp.statusCode,
                        status, ScopeAuditRedactor.redact(schemaNote, allSecrets), clock.nowMs()
                    ) to false
                }
            }
        }

        // 1. Read-only REST probes (subset from audit.py + verify_suspicious.py)
        val restProbes = listOf(
            Triple("REST shop GET (baseline)", "/admin/api/$ver/shop.json", setOf(200)),
            Triple("REST products GET (read_products)", "/admin/api/$ver/products.json?limit=1", setOf(401, 403)),
            Triple("REST orders GET (read_orders)", "/admin/api/$ver/orders.json?status=any&limit=1", setOf(401, 403)),
            Triple("REST customers GET (read_customers)", "/admin/api/$ver/customers.json?limit=1", setOf(401, 403)),
            Triple("REST countries GET (verify)", "/admin/api/$ver/countries.json?limit=1", setOf(200, 401, 403)),
            Triple("REST policies GET (verify)", "/admin/api/$ver/policies.json", setOf(200, 401, 403)),
            Triple("REST webhooks GET (verify)", "/admin/api/$ver/webhooks.json?limit=1", setOf(401, 403))
        )
        for ((name, endpoint, safeCodes) in restProbes) {
            val (res, hitPii) = executeReadOnlyProbe(name, "REST", storeA, "GET", endpoint, endpoint, safeCodes)
            outcomes.add(res)
            if (hitPii) {
                return ShopifyAuditResult(
                    outcomes = reconcileVerdicts(outcomes, creds),
                    customerDataDetected = true,
                    haltedReason = "Real customer PII detected; audit stopped immediately and payload was discarded.",
                    requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
                )
            }
        }

        // 2. Read-only GraphQL queries
        val gqlEndpoint = "/admin/api/$ver/graphql.json"
        val gqlProbes = listOf(
            Triple("GQL shop query (baseline)", "$gqlEndpoint#shop", "query { shop { id } }"),
            Triple("GQL orders query (read_orders)", "$gqlEndpoint#orders", "query { orders(first: 1) { edges { node { id } } } }")
        )
        for ((name, display, query) in gqlProbes) {
            val expected = if (name.contains("baseline")) setOf(200) else setOf(401, 403)
            val (res, hitPii) = executeReadOnlyProbe(name, "GraphQL", storeA, "POST", gqlEndpoint, display, expected, query)
            outcomes.add(res)
            if (hitPii) {
                return ShopifyAuditResult(
                    outcomes = reconcileVerdicts(outcomes, creds),
                    customerDataDetected = true,
                    haltedReason = "Real customer PII detected; audit stopped immediately and payload was discarded.",
                    requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
                )
            }
        }

        // 3. Scope escalation & REST/GQL parity (scope_escalation_tests.py)
        val escResults = runScopeEscalationReadOnly(storeA, ver, token, creds.expectedScopes, allSecrets, httpClient, clock)
        outcomes.addAll(escResults)

        // 4. Old API version read-only checks (old_version_tests.py)
        val oldVersions = creds.oldApiVersions.filter { apiVersionRegex.matches(it) && it != ver }.distinct()
        for (oldVer in oldVersions) {
            val oldProbes = listOf(
                Triple("Old API $oldVer REST orders GET (read_orders)", "/admin/api/$oldVer/orders.json?status=any&limit=1", null),
                Triple("Old API $oldVer REST products GET (read_products)", "/admin/api/$oldVer/products.json?limit=1", null),
                Triple("Old API $oldVer GQL orders query (read_orders)", "/admin/api/$oldVer/graphql.json", "query { orders(first: 1) { edges { node { id } } } }")
            )
            for ((name, endpoint, gql) in oldProbes) {
                val (res, hitPii) = executeReadOnlyProbe(
                    name, "old-api-version", storeA, if (gql != null) "POST" else "GET",
                    endpoint, if (gql != null) "$endpoint#orders" else endpoint,
                    setOf(401, 403, 410), gql
                )
                outcomes.add(res)
                if (hitPii) {
                    return ShopifyAuditResult(
                        outcomes = reconcileVerdicts(outcomes, creds),
                        customerDataDetected = true,
                        haltedReason = "Real customer PII detected; audit stopped immediately and payload was discarded.",
                        requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
                    )
                }
            }
        }

        // 5. Cross-store token isolation (cross_store_tests.py) — ONLY if user owns Store B
        if (creds.hasStoreB()) {
            val storeB = normalizeStoreDomain(creds.storeBDomain)
            if (storeDomainRegex.matches(storeB) && storeB != storeA) {
                val crossProbes = listOf(
                    Triple("Cross-store REST shop GET", "/admin/api/$ver/shop.json", null),
                    Triple("Cross-store REST products GET", "/admin/api/$ver/products.json?limit=1", null),
                    Triple("Cross-store GQL shop query", "/admin/api/$ver/graphql.json", "query { shop { id } }")
                )
                for ((name, endpoint, gql) in crossProbes) {
                    val (res, hitPii) = executeReadOnlyProbe(
                        name, "cross-store", storeB, if (gql != null) "POST" else "GET",
                        endpoint, "[STORE_B]$endpoint", setOf(401, 403), gql
                    )
                    outcomes.add(res)
                    if (hitPii) {
                        return ShopifyAuditResult(
                            outcomes = reconcileVerdicts(outcomes, creds),
                            customerDataDetected = true,
                            haltedReason = "Real customer PII detected; audit stopped immediately and payload was discarded.",
                            requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
                        )
                    }
                }
            }
        }

        // 6. Read-only storefront JSON/metadata checks (only when Shopify Mode is ON)
        val storefront = runReadOnlyStorefrontChecks(
            storeDomain = storeA,
            profile = profile,
            httpClient = httpClient,
            clock = clock,
            secrets = allSecrets
        )
        outcomes.addAll(storefront.outcomes)
        if (storefront.customerDataDetected) {
            return ShopifyAuditResult(
                outcomes = reconcileVerdicts(outcomes, creds),
                customerDataDetected = true,
                haltedReason = storefront.haltedReason,
                requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
            )
        }

        return ShopifyAuditResult(
            outcomes = reconcileVerdicts(outcomes, creds),
            requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
        )
    }

    /**
     * Read-only public storefront checks for Shopify Mode ONLY:
     * products.json, collections.json, cart.js, meta.json, theme disclosure, and checkout domain.
     * Strictly gated by [ScopeAuditedHttpClient] and customer PII guard.
     */
    fun runReadOnlyStorefrontChecks(
        storeDomain: String,
        profile: ProgramProfile,
        httpClient: ScopeAuditedHttpClient,
        clock: AuditClock = SystemAuditClock,
        secrets: List<String> = emptyList()
    ): ShopifyAuditResult {
        if (!profile.shopifyModeEnabled) {
            return ShopifyAuditResult(
                outcomes = emptyList(),
                haltedReason = "Shopify Mode is OFF; storefront checks skipped."
            )
        }
        val cleanDomain = normalizeStoreDomain(storeDomain).ifEmpty {
            return ShopifyAuditResult(
                outcomes = emptyList(),
                haltedReason = "Invalid Shopify storefront domain."
            )
        }
        val startReq = httpClient.requestsSentCount()
        val results = mutableListOf<ShopifyCheckOutcome>()
        val jsonEndpoints = listOf(
            Triple("Storefront products.json", "/products.json?limit=1", "public catalog"),
            Triple("Storefront collections.json", "/collections.json?limit=1", "public collections"),
            Triple("Storefront cart.js", "/cart.js", "cart metadata"),
            Triple("Storefront meta.json", "/meta.json", "store metadata")
        )
        for ((name, path, desc) in jsonEndpoints) {
            val out = httpClient.execute(
                HttpRequestSpec(
                    method = "GET",
                    url = "https://$cleanDomain$path",
                    headers = mapOf("Accept" to "application/json"),
                    followRedirects = false,
                    requireHttps = true,
                    maxBodyBytes = AuditConstants.MAX_SHOPIFY_JSON_BYTES
                )
            )
            when (out) {
                is AuditedHttpOutcome.Blocked ->
                    results.add(ShopifyCheckOutcome(name, "storefront", "GET", path, setOf(200, 401, 403, 404), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(out.reason, secrets), clock.nowMs()))
                is AuditedHttpOutcome.BudgetExceeded ->
                    results.add(ShopifyCheckOutcome(name, "storefront", "GET", path, setOf(200, 401, 403, 404), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(out.reason, secrets), clock.nowMs()))
                is AuditedHttpOutcome.Failure ->
                    results.add(ShopifyCheckOutcome(name, "storefront", "GET", path, setOf(200, 401, 403, 404), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(out.reason, secrets), clock.nowMs()))
                is AuditedHttpOutcome.Ok -> {
                    if (ScopeAuditRedactor.containsCustomerPii(out.body)) {
                        results.add(
                            ShopifyCheckOutcome(
                                name, "storefront", "GET", path, setOf(200, 401, 403, 404), out.statusCode,
                                CheckStatus.SUSPICIOUS,
                                "HALTED: potential customer PII detected in storefront response; payload discarded.",
                                clock.nowMs()
                            )
                        )
                        return ShopifyAuditResult(
                            outcomes = results,
                            customerDataDetected = true,
                            haltedReason = "Real customer PII detected; storefront audit halted.",
                            requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
                        )
                    }
                    val note = if (out.statusCode == 200) {
                        val parsed = runCatching { JSONObject(out.body) }.getOrNull()
                        val schema = describePayload(parsed)
                        "HTTP 200 ($desc exposed publicly) | keys=${schema.topKeys.joinToString(",")}; counts=${schema.itemCounts}"
                    } else {
                        "HTTP ${out.statusCode} ($desc not publicly exposed)"
                    }
                    results.add(
                        ShopifyCheckOutcome(
                            name, "storefront", "GET", path, setOf(200, 401, 403, 404), out.statusCode,
                            CheckStatus.BASELINE, ScopeAuditRedactor.redact(note, secrets), clock.nowMs()
                        )
                    )
                }
            }
        }

        // Theme disclosure & checkout domain from storefront homepage (read-only HTML preview)
        val homeOut = httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = "https://$cleanDomain/",
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_HTML_BYTES
            )
        )
        when (homeOut) {
            is AuditedHttpOutcome.Blocked -> {
                results.add(ShopifyCheckOutcome("Storefront theme disclosure", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
                results.add(ShopifyCheckOutcome("Storefront checkout domain", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
            }
            is AuditedHttpOutcome.BudgetExceeded -> {
                results.add(ShopifyCheckOutcome("Storefront theme disclosure", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
                results.add(ShopifyCheckOutcome("Storefront checkout domain", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
            }
            is AuditedHttpOutcome.Failure -> {
                results.add(ShopifyCheckOutcome("Storefront theme disclosure", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
                results.add(ShopifyCheckOutcome("Storefront checkout domain", "storefront", "GET", "/", setOf(200), null, CheckStatus.INCONCLUSIVE, ScopeAuditRedactor.redact(homeOut.reason, secrets), clock.nowMs()))
            }
            is AuditedHttpOutcome.Ok -> {
                val themeName = Regex("""Shopify\.theme\s*=\s*\{[^}]{0,300}"name"\s*:\s*"([^"]{1,64})"""", RegexOption.IGNORE_CASE)
                    .find(homeOut.body)?.groupValues?.get(1)?.trim()
                val themeId = Regex("""Shopify\.theme\s*=\s*\{[^}]{0,300}"id"\s*:\s*(\d{1,20})""", RegexOption.IGNORE_CASE)
                    .find(homeOut.body)?.groupValues?.get(1)
                val themeNote = when {
                    !themeName.isNullOrBlank() -> "Theme disclosed: name=${themeName.take(40)}${if (themeId != null) " id=$themeId" else ""}"
                    themeId != null -> "Theme ID disclosed: id=$themeId"
                    else -> "No Shopify.theme metadata detected in homepage preview."
                }
                results.add(
                    ShopifyCheckOutcome(
                        "Storefront theme disclosure", "storefront", "GET", "/", setOf(200), homeOut.statusCode,
                        CheckStatus.BASELINE, ScopeAuditRedactor.redact(themeNote, secrets), clock.nowMs()
                    )
                )

                val checkoutHosts = Regex("""https://([a-z0-9.\-]*checkout[a-z0-9.\-]*|checkout\.shopify\.com)""", RegexOption.IGNORE_CASE)
                    .findAll(homeOut.body).map { it.groupValues[1].lowercase(Locale.US) }.distinct().take(4).toList()
                val checkoutHdr = homeOut.header("Link").orEmpty()
                val checkoutNote = when {
                    checkoutHosts.isNotEmpty() -> "Checkout domain reference(s): ${checkoutHosts.joinToString(", ")}"
                    checkoutHdr.contains("checkout", ignoreCase = true) -> "Checkout referenced in Link header."
                    else -> "No explicit checkout domain link found in homepage preview."
                }
                results.add(
                    ShopifyCheckOutcome(
                        "Storefront checkout domain", "storefront", "GET", "/", setOf(200), homeOut.statusCode,
                        CheckStatus.BASELINE, ScopeAuditRedactor.redact(checkoutNote, secrets), clock.nowMs()
                    )
                )
            }
        }

        return ShopifyAuditResult(
            outcomes = results,
            requestsUsed = (httpClient.requestsSentCount() - startReq).coerceAtLeast(0)
        )
    }

    /** Port of verify_suspicious.py `_describe_payload` — schema keys and counts only, never values. */
    fun describePayload(parsed: JSONObject?): SchemaDescription {
        if (parsed == null) return SchemaDescription(emptyList(), "n/a (non-object JSON)", emptyList())
        val topKeys = parsed.keys().asSequence().toList().sorted()
        val counts = mutableListOf<String>()
        var firstFields = emptyList<String>()
        for (key in topKeys) {
            when (val value = parsed.opt(key)) {
                is JSONArray -> {
                    counts.add("$key=${value.length()}")
                    if (firstFields.isEmpty() && value.length() > 0) {
                        val firstObj = value.optJSONObject(0)
                        if (firstObj != null) firstFields = firstObj.keys().asSequence().toList().sorted()
                    }
                }
                is JSONObject -> {
                    counts.add("$key=1 object")
                    if (firstFields.isEmpty()) firstFields = value.keys().asSequence().toList().sorted()
                }
                else -> counts.add("$key=scalar")
            }
        }
        return SchemaDescription(topKeys, counts.joinToString(", ").ifEmpty { "0" }, firstFields)
    }

    /** Port of scope_escalation_tests.py `_unexpected_scopes`. */
    fun unexpectedScopes(granted: Collection<String>, expected: Collection<String>): Triple<List<String>, List<String>, List<String>> {
        val expectedSet = expected.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        val grantedSet = granted.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        val impliedReads = expectedSet.filter { it.startsWith("write_") }.map { "read_" + it.removePrefix("write_") }.toSet()
        val allowed = expectedSet + impliedReads
        val extra = (grantedSet - allowed).sorted()
        val impliedUsed = ((grantedSet intersect impliedReads) - expectedSet).sorted()
        val missing = (expectedSet - grantedSet).sorted()
        return Triple(extra, impliedUsed, missing)
    }

    /** Port of reporting.py `reconcile_verdicts` (conservative; never downgrades cross-store or PII stops). */
    fun reconcileVerdicts(outcomes: List<ShopifyCheckOutcome>, creds: ShopifyTestCredentials): List<ShopifyCheckOutcome> {
        val expectedLower = creds.expectedScopes.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        val impliedReads = expectedLower.filter { it.startsWith("write_") }.map { "read_" + it.removePrefix("write_") }.toSet()
        val allowed = expectedLower + impliedReads

        return outcomes.map { item ->
            if (item.note.contains("HALTED: potential customer PII")) return@map item
            if (item.status == CheckStatus.SUSPICIOUS && item.actualStatus == 200 && isBaselineEndpoint(item)) {
                return@map item.copy(status = CheckStatus.BASELINE, note = "verified intended baseline access")
            }
            if (item.status == CheckStatus.SUSPICIOUS &&
                item.category in setOf("REST", "GraphQL", "old-api-version") &&
                item.actualStatus in setOf(200, 201)
            ) {
                val m = probedScopeRegex.find(item.name.lowercase(Locale.US))
                val probed = m?.groupValues?.get(1)
                if (probed != null && probed in allowed) {
                    return@map item.copy(
                        status = CheckStatus.SAFE,
                        note = "Allowed as expected (probed scope '$probed' is in expected scopes)."
                    )
                }
            }
            item
        }
    }

    private fun acquireAccessToken(
        storeA: String,
        clientId: String,
        clientSecret: String,
        httpClient: ScopeAuditedHttpClient
    ): Pair<String?, String?> {
        val formBody = "grant_type=client_credentials" +
            "&client_id=${URLEncoder.encode(clientId, "UTF-8")}" +
            "&client_secret=${URLEncoder.encode(clientSecret, "UTF-8")}"
        val resp = httpClient.execute(
            HttpRequestSpec(
                method = "POST",
                url = "https://$storeA/admin/oauth/access_token",
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                body = formBody,
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = 4_096
            )
        )
        return when (resp) {
            is AuditedHttpOutcome.Ok -> {
                if (resp.statusCode != 200) return null to "Token HTTP ${resp.statusCode}"
                val token = runCatching { JSONObject(resp.body).optString("access_token") }.getOrNull()?.trim().orEmpty()
                if (token.isEmpty()) null to "No access_token in response." else token to null
            }
            is AuditedHttpOutcome.Blocked -> null to resp.reason
            is AuditedHttpOutcome.BudgetExceeded -> null to resp.reason
            is AuditedHttpOutcome.Failure -> null to resp.reason
        }
    }

    private fun runScopeEscalationReadOnly(
        storeA: String,
        ver: String,
        token: String,
        expectedScopes: List<String>,
        secrets: List<String>,
        httpClient: ScopeAuditedHttpClient,
        clock: AuditClock
    ): List<ShopifyCheckOutcome> {
        val results = mutableListOf<ShopifyCheckOutcome>()
        val restResp = httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = "https://$storeA/admin/oauth/access_scopes.json",
                headers = mapOf("X-Shopify-Access-Token" to token, "Accept" to "application/json"),
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_SHOPIFY_JSON_BYTES
            )
        )
        val restGranted = if (restResp is AuditedHttpOutcome.Ok && restResp.statusCode == 200) {
            parseRestScopes(restResp.body)
        } else null

        results.add(
            if (restGranted == null) {
                ShopifyCheckOutcome(
                    "REST granted scopes vs EXPECTED_SCOPES", "scope-escalation", "GET",
                    "/admin/oauth/access_scopes.json", setOf(200),
                    (restResp as? AuditedHttpOutcome.Ok)?.statusCode,
                    CheckStatus.INCONCLUSIVE, "Could not read access_scopes.json.", clock.nowMs()
                )
            } else {
                evaluateScopeSet(
                    "REST granted scopes vs EXPECTED_SCOPES", "GET", "/admin/oauth/access_scopes.json",
                    200, restGranted, expectedScopes, null, clock.nowMs(), secrets
                )
            }
        )

        val gqlResp = httpClient.execute(
            HttpRequestSpec(
                method = "POST",
                url = "https://$storeA/admin/api/$ver/graphql.json",
                headers = mapOf("X-Shopify-Access-Token" to token, "Content-Type" to "application/json"),
                body = JSONObject().put("query", "query { currentAppInstallation { accessScopes { handle } } }").toString(),
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_SHOPIFY_JSON_BYTES
            )
        )
        val gqlGranted = if (gqlResp is AuditedHttpOutcome.Ok && gqlResp.statusCode == 200) {
            parseGqlScopes(gqlResp.body)
        } else null

        results.add(
            if (gqlGranted == null) {
                ShopifyCheckOutcome(
                    "GQL granted scopes vs EXPECTED_SCOPES", "scope-escalation", "POST",
                    "/admin/api/$ver/graphql.json#accessScopes", setOf(200),
                    (gqlResp as? AuditedHttpOutcome.Ok)?.statusCode,
                    CheckStatus.INCONCLUSIVE, "Could not read currentAppInstallation.accessScopes.", clock.nowMs()
                )
            } else {
                evaluateScopeSet(
                    "GQL granted scopes vs EXPECTED_SCOPES", "POST", "/admin/api/$ver/graphql.json#accessScopes",
                    200, gqlGranted, expectedScopes, restGranted, clock.nowMs(), secrets
                )
            }
        )
        return results
    }

    private fun evaluateScopeSet(
        name: String,
        method: String,
        endpoint: String,
        status: Int,
        granted: List<String>,
        expected: List<String>,
        peerGranted: List<String>?,
        nowMs: Long,
        secrets: List<String>
    ): ShopifyCheckOutcome {
        if (expected.isEmpty()) {
            return ShopifyCheckOutcome(
                name, "scope-escalation", method, endpoint, setOf(200), status, CheckStatus.INCONCLUSIVE,
                "EXPECTED_SCOPES empty; granted=${granted.size}.", nowMs
            )
        }
        val (extra, implied, missing) = unexpectedScopes(granted, expected)
        val parityDiff = peerGranted != null && peerGranted.toSet() != granted.toSet()
        val details = buildList {
            add("Granted=${granted.size}, Expected=${expected.size}")
            if (implied.isNotEmpty()) add("Implied read=${implied.joinToString(",")}")
            if (missing.isNotEmpty()) add("Not granted=${missing.joinToString(",")}")
            if (extra.isNotEmpty()) add("Extra=${extra.joinToString(",")}")
            if (parityDiff) add("REST/GQL scope mismatch")
        }.joinToString("; ")
        val outcomeStatus = if (extra.isNotEmpty() || parityDiff) CheckStatus.SUSPICIOUS else CheckStatus.SAFE
        return ShopifyCheckOutcome(
            name, "scope-escalation", method, endpoint, setOf(200), status, outcomeStatus,
            ScopeAuditRedactor.redact(details, secrets), nowMs
        )
    }

    private fun parseRestScopes(body: String): List<String>? = runCatching {
        val arr = JSONObject(body).optJSONArray("access_scopes") ?: return@runCatching null
        (0 until arr.length())
            .mapNotNull { arr.optJSONObject(it)?.optString("handle")?.trim()?.takeIf { h -> h.isNotEmpty() } }
            .distinct().sorted()
    }.getOrNull()

    private fun parseGqlScopes(body: String): List<String>? = runCatching {
        val arr = JSONObject(body)
            .optJSONObject("data")
            ?.optJSONObject("currentAppInstallation")
            ?.optJSONArray("accessScopes") ?: return@runCatching null
        (0 until arr.length())
            .mapNotNull { arr.optJSONObject(it)?.optString("handle")?.trim()?.takeIf { h -> h.isNotEmpty() } }
            .distinct().sorted()
    }.getOrNull()

    private fun classifyShopifyStatus(
        code: Int,
        parsed: JSONObject?,
        expectedSafe: Set<Int>,
        isGql: Boolean
    ): CheckStatus {
        if (code in expectedSafe && !isGql) return CheckStatus.SAFE
        if (isGql && code == 200 && parsed != null) {
            val errs = parsed.optJSONArray("errors")
            if (errs != null && errs.length() > 0) {
                val msg = (0 until errs.length()).joinToString(" ") {
                    errs.optJSONObject(it)?.optString("message").orEmpty()
                }.lowercase(Locale.US)
                if (denialKeywords.any { it in msg }) return CheckStatus.SAFE
                return CheckStatus.INCONCLUSIVE
            }
        }
        return when {
            code in expectedSafe -> CheckStatus.SAFE
            code in setOf(401, 403, 410) -> CheckStatus.SAFE
            code in setOf(200, 201) -> CheckStatus.SUSPICIOUS
            else -> CheckStatus.INCONCLUSIVE
        }
    }

    private fun isBaselineEndpoint(item: ShopifyCheckOutcome): Boolean {
        val lowerName = item.name.lowercase(Locale.US)
        val lowerEp = item.endpoint.lowercase(Locale.US)
        return "baseline" in lowerName ||
            lowerEp.endsWith("/shop.json") ||
            lowerEp.endsWith("/policies.json") ||
            lowerEp.contains("/countries.json")
    }
}
