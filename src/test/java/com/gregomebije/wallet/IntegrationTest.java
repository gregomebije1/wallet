package com.gregomebije.ledger;

import com.gregomebije.wallet.integration.LedgerClient;
import com.gregomebije.wallet.dto.Models.*;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Requires Docker. Runs Flyway migrations on Postgres. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LedgerSystemIntegrationTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl);
        r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired MockMvc mockMvc;

    private static final String BASE = "/api/wallet/v1";
    private static final String PASSWORD = "password";
    private static final String IDEM = "X-Idempotency-Key";

    // shared state across ordered tests
    static String emailA = "alice-" + UUID.randomUUID() + "@example.com";
    static String emailB = "bob-" + UUID.randomUUID() + "@example.com";
    static String walletA, walletB, tokenA, tokenB;

    @Autowired
    LedgerClient ledgerClient;

    private String email;
    private String tenantId;
    private String token;

    // =====================================================================
    // helpers
    // =====================================================================
    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private ResultActions postJson(String path, String token, String idemKey, String body) throws Exception {
        var req = post(BASE + path).contentType(MediaType.APPLICATION_JSON).content(body);
        if (token != null) req.header("Authorization", "Bearer " + token);
        if (idemKey != null) req.header(IDEM, idemKey);
        return mockMvc.perform(req);
    }

    private String read(MvcResult r, String path) throws Exception {
        Object v = JsonPath.read(r.getResponse().getContentAsString(), path);
        return String.valueOf(v);
    }

    private String register(String email) throws Exception {
        MvcResult r = postJson("/register", null, null,
                """
                {"email":"%s","password":"%s"}""".formatted(email, PASSWORD))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.data").exists())
                .andReturn();
        return read(r, "$.data"); // wallet id
    }

    private String login(String email) throws Exception {
        MvcResult r = postJson("/login", null, null,
                """
                {"email":"%s","password":"%s"}""".formatted(email, PASSWORD))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();
        return read(r, "$.accessToken");
    }

    private ResultActions deposit(String token, String walletId, String key, long amount, String currency) throws Exception {
        return postJson("/deposit", token, key,
                """
                {"walletId":"%s","amount":%d,"currency":"%s","cardToken":"tok_test"}"""
                        .formatted(walletId, amount, currency));
    }

    private ResultActions transfer(String token, String from, String to, long amount, String key) throws Exception {
        return postJson("/transfer", token, key,
                """
                {"senderWalletId":"%s","receiverWalletId":"%s","currency":"USD","amount":%d}"""
                        .formatted(from, to, amount));
    }

    private ResultActions purchase(String token, String walletId, long amount, String key) throws Exception {
        return postJson("/purchase", token, key,
                """
                {"walletId":"%s","amount":%d,"currency":"USD","vendor":{"type":"MERCHANT","reference":"order-%s"}}"""
                        .formatted(walletId, amount, uuid()));
    }

    private static String chargePayload(String type, String chargeId) {
        return """
                {"type":"%s","charge_id":"%s"}""".formatted(type, chargeId);
    }

    private String sign(String payload) throws Exception {
        MvcResult r = mockMvc.perform(post(BASE + "/webhooks/sign")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.signature").value(startsWith("sha256=")))
                .andReturn();
        return read(r, "$.signature");
    }

    private ResultActions gateway(String payload, String idemKey, String signature) throws Exception {
        var req = post(BASE + "/webhooks/gateway").contentType(MediaType.APPLICATION_JSON).content(payload);
        if (idemKey != null) req.header("Idempotency-Key", idemKey);
        if (signature != null) req.header("X-Signature", signature);
        return mockMvc.perform(req);
    }

    /** Deposit, then deliver a signed charge.captured webhook so the funds become available. */
    private void fund(String token, String walletId, long amount) throws Exception {
        String chargeId = uuid();
        deposit(token, walletId, chargeId, amount, "USD").andExpect(status().isOk());
        String payload = chargePayload("charge.captured", chargeId);
        gateway(payload, uuid(), sign(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));
    }

    private ResultActions balances(String token) throws Exception {
        return mockMvc.perform(post(BASE + "/balances/as_of")
                .header("Authorization", "Bearer " + token)
                .header(IDEM, uuid())
                .param("as_of", Instant.now().plusSeconds(30).toString()));
    }

    private long available(String token, String walletId) throws Exception {
        MvcResult r = balances(token).andExpect(status().isOk()).andReturn();
        List<?> v = JsonPath.read(r.getResponse().getContentAsString(),
                "$.wallets[?(@.wallet_id=='" + walletId + "')].available");
        assertThat(v).as("wallet %s present in balances", walletId).isNotEmpty();
        return ((Number) v.get(0)).longValue();
    }


    private String login(String email, String password) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/wallet/v1/login").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"%s","password":"password"}""".formatted(email)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").exists()).andReturn();
        return "Bearer " + JsonPath.<String>read(r.getResponse().getContentAsString(), "$.accessToken");
    }

    // ----- Tests -----
    // =====================================================================
    // 1. Registration & login
    // =====================================================================
    /*
    @Test @Order(1) @DisplayName("Ledger System Onboarding: register user, login, setup accounts")
    void LedgerSystemOnboarding() throws Exception {
        MvcResult r = mockMvc.perform(get("/api/wallet/v1/api/wallet/v1/setup")
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated()).andReturn();
        String ledgerToken = r.getResponse().getContentAsString();
        assertThat(ledgerToken).isEqualTo("Setup complete");
    }
    */

   

    @Test @Order(1) @DisplayName("Ledger System Onboarding: register user, login, setup accounts")
    void onboard() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        email = "wallet-" + suffix + "@mangital.com";
        tenantId = "wallet-tenant" + suffix;

        ledgerClient.registerUser(new CreateLedgerUserRequest(email, "password", "F", "L"));
        ledgerClient.registerTenant(new CreateTenantRequest(email, tenantId, "Mangital ltd"));
        token = ledgerClient.login(new LoginRequest(tenantId, email, "password"));
    }

    @Test @Order(2) @DisplayName("Wallet Registeration: register user, login")
    void walletRegisteration() throws Exception {
         mockMvc.perform(post("/api/wallet/v1/register").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"%s","password":"password"}""".formatted(emailA)))
                .andExpect(status().isCreated());
        //walletToken = login("johndoe@wallet.com", "password");
    }

    /*
    @Test @Order(3) @DisplayName("Login with wrong password -> 400")
    void badLogin() throws Exception {
        mockMvc.perform(post("/api/wallet/v1/login").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"johndoe@mangital.com","password":"password"}"""))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/wallet/v1/login").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"johndoe@mangital.com","password":"wrong"}"""))
                .andExpect(status().isBadRequest());
    }

    @Test @Order(4) @DisplayName("Register: creates user and returns wallet id")
    void registerUsers() throws Exception {
        walletA = register(emailA);
        walletB = register(emailB);
        assertThat(UUID.fromString(walletA)).isNotNull();
        assertThat(walletA).isNotEqualTo(walletB);
    }

    @Test @Order(2) @DisplayName("Register: duplicate email rejected")
    void registerDuplicate() throws Exception {
        postJson("/register", null, null,
                """
                {"email":"%s","password":"%s"}""".formatted(emailA, PASSWORD))
                .andExpect(status().is4xxClientError());
    }

    @Test @Order(3) @DisplayName("Register: invalid payload rejected")
    void registerInvalid() throws Exception {
        postJson("/register", null, null, """
                {"email":"not-an-email","password":""}""")
                .andExpect(status().is4xxClientError());
    }

    @Test @Order(4) @DisplayName("Login: valid credentials return access token")
    void loginOk() throws Exception {
        tokenA = login(emailA);
        tokenB = login(emailB);
    }

    @Test @Order(5) @DisplayName("Login: wrong password and unknown user rejected")
    void loginBad() throws Exception {
        postJson("/login", null, null,
                """
                {"email":"%s","password":"wrong-password"}""".formatted(emailA))
                .andExpect(status().is4xxClientError());
        postJson("/login", null, null,
                """
                {"email":"nobody-%s@example.com","password":"%s"}""".formatted(uuid(), PASSWORD))
                .andExpect(status().is4xxClientError());
    }

    // =====================================================================
    // 2. Auth guard
    // =====================================================================
    @Test @Order(6) @DisplayName("Auth: protected endpoints reject missing or invalid token")
    void protectedEndpointsNeedToken() throws Exception {
        deposit(null, walletA, uuid(), 1000, "USD").andExpect(status().is4xxClientError());
        transfer(null, walletA, walletB, 100, uuid()).andExpect(status().is4xxClientError());
        purchase(null, walletA, 100, uuid()).andExpect(status().is4xxClientError());
        mockMvc.perform(get(BASE + "/transactions").header(IDEM, uuid()))
                .andExpect(status().is4xxClientError());
        deposit("not.a.jwt", walletA, uuid(), 1000, "USD").andExpect(status().is4xxClientError());
    }

    // =====================================================================
    // 3. Deposit
    // =====================================================================
    @Test @Order(10) @DisplayName("Deposit: accepted as PENDING with 1% fee")
    void depositOk() throws Exception {
        String key = uuid();
        deposit(tokenA, walletA, key, 30000, "USD")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotencyKey").value(key))
                .andExpect(jsonPath("$.walletId").value(walletA))
                .andExpect(jsonPath("$.serviceType").value("FUND"))
                .andExpect(jsonPath("$.amount").value(30000))
                .andExpect(jsonPath("$.fee").value(300))
                .andExpect(jsonPath("$.serviceStatus").value("PENDING"))
                .andExpect(jsonPath("$.createdAt").exists());
    }

    @Test @Order(11) @DisplayName("Deposit: replaying an idempotency key does not create a second deposit")
    void depositIdempotent() throws Exception {
        String key = uuid();
        deposit(tokenA, walletA, key, 5000, "USD").andExpect(status().isOk());

        int replayStatus = deposit(tokenA, walletA, key, 5000, "USD")
                .andReturn().getResponse().getStatus();
        // Either replays the stored result (200) or reports a conflict (409). Never a 5xx or a new record.
        assertThat(replayStatus).isIn(200, 409);
    }

    @Test @Order(12) @DisplayName("Deposit: missing idempotency header -> 400")
    void depositMissingIdempotencyKey() throws Exception {
        deposit(tokenA, walletA, null, 1000, "USD").andExpect(status().isBadRequest());
    }

    @Test @Order(13) @DisplayName("Deposit: invalid amount or currency rejected")
    void depositInvalid() throws Exception {
        deposit(tokenA, walletA, uuid(), 0, "USD").andExpect(status().is4xxClientError());
        deposit(tokenA, walletA, uuid(), -500, "USD").andExpect(status().is4xxClientError());
        deposit(tokenA, walletA, uuid(), 1000, "XXX-NOT-A-CCY").andExpect(status().is4xxClientError());
    }

    @Test @Order(14) @DisplayName("Deposit: cannot deposit into another user's wallet")
    void depositToForeignWallet() throws Exception {
        deposit(tokenA, walletB, uuid(), 1000, "USD").andExpect(status().is4xxClientError());
    }

    @Test @Order(15) @DisplayName("Deposit: unknown wallet rejected")
    void depositUnknownWallet() throws Exception {
        deposit(tokenA, uuid(), uuid(), 1000, "USD").andExpect(status().is4xxClientError());
    }

    // =====================================================================
    // 4. Gateway webhooks
    // =====================================================================
    @Test @Order(20) @DisplayName("Webhook sign: returns sha256 signature, deterministic for same payload")
    void webhookSign() throws Exception {
        String payload = chargePayload("charge.captured", uuid());
        String s1 = sign(payload);
        String s2 = sign(payload);
        assertThat(s1).isEqualTo(s2).startsWith("sha256=");
        assertThat(sign(chargePayload("charge.captured", uuid()))).isNotEqualTo(s1);
    }

    @Test @Order(21) @DisplayName("Webhook gateway: valid signature accepted")
    void webhookValid() throws Exception {
        String chargeId = uuid();
        deposit(tokenA, walletA, chargeId, 10000, "USD").andExpect(status().isOk());
        String payload = chargePayload("charge.captured", chargeId);
        gateway(payload, uuid(), sign(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true));
    }

    @Test @Order(22) @DisplayName("Webhook gateway: replayed event is acknowledged and not applied twice")
    void webhookReplay() throws Exception {
        long before = available(tokenA, walletA);

        String chargeId = uuid();
        deposit(tokenA, walletA, chargeId, 10000, "USD").andExpect(status().isOk());
        String payload = chargePayload("charge.captured", chargeId);
        String sig = sign(payload);
        String eventKey = uuid();

        gateway(payload, eventKey, sig).andExpect(status().isOk());
        long afterFirst = available(tokenA, walletA);
        assertThat(afterFirst).isGreaterThan(before);

        gateway(payload, eventKey, sig).andExpect(status().isOk()).andExpect(jsonPath("$.received").value(true));
        assertThat(available(tokenA, walletA)).isEqualTo(afterFirst);
    }

    @Test @Order(23) @DisplayName("Webhook gateway: bad or missing signature rejected")
    void webhookBadSignature() throws Exception {
        String payload = chargePayload("charge.captured", uuid());
        gateway(payload, uuid(), "sha256=" + "0".repeat(64)).andExpect(status().is4xxClientError());
        gateway(payload, uuid(), null).andExpect(status().is4xxClientError());
    }

    @Test @Order(24) @DisplayName("Webhook gateway: signature does not match tampered body")
    void webhookTamperedBody() throws Exception {
        String original = chargePayload("charge.captured", uuid());
        String signature = sign(original);
        String tampered = chargePayload("charge.captured", uuid());
        gateway(tampered, uuid(), signature).andExpect(status().is4xxClientError());
    }

    // =====================================================================
    // 5. Balances
    // =====================================================================
    @Test @Order(30) @DisplayName("Balances: as_of returns wallet balances")
    void balancesAsOf() throws Exception {
        balances(tokenA)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.AsOf").exists())
                .andExpect(jsonPath("$.wallets").isArray())
                .andExpect(jsonPath("$.wallets[?(@.wallet_id=='" + walletA + "')].available").isNotEmpty())
                .andExpect(jsonPath("$.wallets[?(@.wallet_id=='" + walletA + "')].held").isNotEmpty());
    }

    @Test @Order(31) @DisplayName("Balances: captured deposits are reflected; users only see their own wallets")
    void balancesReflectFundingAndIsolation() throws Exception {
        assertThat(available(tokenA, walletA)).isGreaterThan(0);

        MvcResult r = balances(tokenB).andExpect(status().isOk()).andReturn();
        List<?> leaked = JsonPath.read(r.getResponse().getContentAsString(),
                "$.wallets[?(@.wallet_id=='" + walletA + "')]");
        assertThat(leaked).as("user B must not see user A's wallet").isEmpty();
    }

    @Test @Order(32) @DisplayName("Balances: invalid as_of or missing params rejected")
    void balancesInvalid() throws Exception {
        mockMvc.perform(post(BASE + "/balances/as_of")
                        .header("Authorization", "Bearer " + tokenA).header(IDEM, uuid())
                        .param("as_of", "not-a-date"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post(BASE + "/balances/as_of")
                        .header("Authorization", "Bearer " + tokenA).header(IDEM, uuid()))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post(BASE + "/balances/as_of")
                        .header("Authorization", "Bearer " + tokenA)
                        .param("as_of", Instant.now().toString()))
                .andExpect(status().isBadRequest());
    }

    // =====================================================================
    // 6. Transfer
    // =====================================================================
    @Test @Order(40) @DisplayName("Transfer: moves funds from sender to receiver")
    void transferOk() throws Exception {
        fund(tokenA, walletA, 50000);
        long senderBefore = available(tokenA, walletA);
        long receiverBefore = available(tokenB, walletB);

        transfer(tokenA, walletA, walletB, 1000, uuid())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionId").isNotEmpty())
                .andExpect(jsonPath("$.type").isNotEmpty())
                .andExpect(jsonPath("$.status").isNotEmpty())
                .andExpect(jsonPath("$.amount").value(1000));

        assertThat(available(tokenB, walletB)).isEqualTo(receiverBefore + 1000);
        assertThat(available(tokenA, walletA)).isLessThanOrEqualTo(senderBefore - 1000);
    }

    @Test @Order(41) @DisplayName("Transfer: replaying an idempotency key does not move funds twice")
    void transferIdempotent() throws Exception {
        String key = uuid();
        transfer(tokenA, walletA, walletB, 500, key).andExpect(status().isOk());
        long receiverAfterFirst = available(tokenB, walletB);

        int replay = transfer(tokenA, walletA, walletB, 500, key).andReturn().getResponse().getStatus();
        assertThat(replay).isIn(200, 409);
        assertThat(available(tokenB, walletB)).isEqualTo(receiverAfterFirst);
    }

    @Test @Order(42) @DisplayName("Transfer: insufficient funds rejected")
    void transferInsufficientFunds() throws Exception {
        long receiverBefore = available(tokenB, walletB);
        transfer(tokenA, walletA, walletB, 999_999_999_999L, uuid()).andExpect(status().is4xxClientError());
        assertThat(available(tokenB, walletB)).isEqualTo(receiverBefore);
    }

    @Test @Order(43) @DisplayName("Transfer: invalid input rejected")
    void transferInvalid() throws Exception {
        transfer(tokenA, walletA, walletB, 0, uuid()).andExpect(status().is4xxClientError());
        transfer(tokenA, walletA, walletB, -100, uuid()).andExpect(status().is4xxClientError());
        transfer(tokenA, walletA, walletA, 100, uuid()).andExpect(status().is4xxClientError());
        transfer(tokenA, walletA, uuid(), 100, uuid()).andExpect(status().is4xxClientError());
        transfer(tokenA, walletA, walletB, 100, null).andExpect(status().isBadRequest());
    }

    @Test @Order(44) @DisplayName("Transfer: cannot send from a wallet you do not own")
    void transferFromForeignWallet() throws Exception {
        long victimBefore = available(tokenA, walletA);
        transfer(tokenB, walletA, walletB, 100, uuid()).andExpect(status().is4xxClientError());
        assertThat(available(tokenA, walletA)).isEqualTo(victimBefore);
    }

    // =====================================================================
    // 7. Purchase
    // =====================================================================
    @Test @Order(50) @DisplayName("Purchase: places a hold against the wallet")
    void purchaseOk() throws Exception {
        purchase(tokenA, walletA, 700, uuid())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionId").isNotEmpty())
                .andExpect(jsonPath("$.type").isNotEmpty())
                .andExpect(jsonPath("$.status").isNotEmpty())
                .andExpect(jsonPath("$.held").value(greaterThan(0)));
    }

    @Test @Order(51) @DisplayName("Purchase: replaying an idempotency key returns the same transaction")
    void purchaseIdempotent() throws Exception {
        String key = uuid();
        MvcResult first = purchase(tokenA, walletA, 300, key).andExpect(status().isOk()).andReturn();
        String txId = read(first, "$.transactionId");

        MvcResult replay = purchase(tokenA, walletA, 300, key).andReturn();
        int s = replay.getResponse().getStatus();
        assertThat(s).isIn(200, 409);
        if (s == 200) {
            assertThat(read(replay, "$.transactionId")).isEqualTo(txId);
        }
    }

    @Test @Order(52) @DisplayName("Purchase: insufficient funds and invalid input rejected")
    void purchaseInvalid() throws Exception {
        purchase(tokenA, walletA, 999_999_999_999L, uuid()).andExpect(status().is4xxClientError());
        purchase(tokenA, walletA, 0, uuid()).andExpect(status().is4xxClientError());
        purchase(tokenA, walletA, -5, uuid()).andExpect(status().is4xxClientError());
        purchase(tokenA, walletA, 100, null).andExpect(status().isBadRequest());
        postJson("/purchase", tokenA, uuid(), """
                {"walletId":"%s","amount":100,"currency":"USD"}""".formatted(walletA))
                .andExpect(status().is4xxClientError()); // vendor missing
    }

    @Test @Order(53) @DisplayName("Purchase: cannot spend from another user's wallet")
    void purchaseFromForeignWallet() throws Exception {
        purchase(tokenB, walletA, 100, uuid()).andExpect(status().is4xxClientError());
    }

    // =====================================================================
    // 8. Transactions & setup
    // =====================================================================
    @Test @Order(60) @DisplayName("Transactions: lists the caller's transactions")
    void transactionsList() throws Exception {
        mockMvc.perform(get(BASE + "/transactions")
                        .header("Authorization", "Bearer " + tokenA).header(IDEM, uuid()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isNotEmpty());
    }

    @Test @Order(61) @DisplayName("Transactions: missing idempotency header rejected")
    void transactionsMissingHeader() throws Exception {
        mockMvc.perform(get(BASE + "/transactions").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isBadRequest());
    }

    @Test @Order(62) @DisplayName("Transactions: a user with no activity does not see other users' data")
    void transactionsIsolation() throws Exception {
        String email = "carol-" + UUID.randomUUID() + "@example.com";
        register(email);
        String tokenC = login(email);
        MvcResult r = mockMvc.perform(get(BASE + "/transactions")
                        .header("Authorization", "Bearer " + tokenC).header(IDEM, uuid()))
                .andExpect(status().isOk()).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(body).doesNotContain(walletA).doesNotContain(walletB);
    }

    @Test @Order(63) @DisplayName("Setup: endpoint responds without a server error")
    void setupSmoke() throws Exception {
        int s = mockMvc.perform(get(BASE + "/setup").header("Authorization", "Bearer " + tokenA))
                .andReturn().getResponse().getStatus();
        assertThat(s).isLessThan(500);
    }
    */
}