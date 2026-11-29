package com.gregomebije.wallet;

import com.gregomebije.wallet.integration.LedgerClient;
import com.gregomebije.wallet.dto.Models.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.springframework.web.client.RestClientResponseException;


import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "services.ledger.base-url=http://localhost:8081",
                "services.gateway.base-url=http://localhost:8082"
        })

@Testcontainers
class LedgerClientTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    LedgerClient ledgerClient;

    private String email;
    private String tenantId;
    private String token;

    @BeforeEach
    void onboard() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        email = "wallet-" + suffix + "@mangital.com";
        tenantId = "wallet-tenant" + suffix;

        ledgerClient.registerUser(new CreateLedgerUserRequest(email, "password", "F", "L"));
        ledgerClient.registerTenant(new CreateTenantRequest(email, tenantId, "Mangital ltd"));
        token = ledgerClient.login(new LoginRequest(tenantId, email, "password"));
    }

    // ---------- Happy path ----------
    @Test
    @DisplayName("onboarding -> login -> create accounts -> post balanced transaction")
    void fullFlow() {
        assertThat(token).isNotBlank();

        String aliceId = createAccount("Greg wallet").toString();
        String fundingId = createAccount("Funding account").toString();

        String result = ledgerClient.postTransaction(
                token,
                balancedTx("fund-" + UUID.randomUUID().toString(), fundingId, aliceId)
        );

        assertThat(result).startsWith("Ledger entry balance block recorded successfully:");
    }

    // ---------- Onboarding errors ----------
    
    @Test
    @DisplayName("registerUser -> duplicate email -> 400")
    void registerUser_duplicateEmail() {
        assertThatThrownBy(() ->
                ledgerClient.registerUser(new CreateLedgerUserRequest(email, "password", ".", ".")))
                .isInstanceOfSatisfying(RestClientResponseException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getResponseBodyAsString()).contains("Email already exist.");
                });
    }
    
    
    @Test
    @DisplayName("login -> wrong password -> 4xx")
    void login_wrongPassword() {
        assertThatThrownBy(() ->
                ledgerClient.login(new LoginRequest(tenantId, email, "wrong-password")))
                .isInstanceOfSatisfying(RestClientResponseException.class,
                        ex -> assertThat(ex.getStatusCode().is4xxClientError()).isTrue());
    }

    // ---------- Security ----------
    @Test
    @DisplayName("createAccount -> no token -> 401")
    void createAccount_noToken() {
        assertThatThrownBy(() ->
                ledgerClient.createAccount(null, newAccount("No token account")))
                .isInstanceOfSatisfying(RestClientResponseException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(401));
    }
    
    // ---------- Ledger rules ----------

    @Test
    @DisplayName("postTransaction -> unbalanced -> 400")
    void postTransaction_unbalanced() {
        String aliceId = createAccount("Alice wallet").toString();
        String fundingId = createAccount("Funding account").toString();

        CreateLedgerRequest unbalanced = new CreateLedgerRequest(
                "Unbalanced",
                "unbalanced-" + UUID.randomUUID(),
                List.of(
                        new LedgerLine(fundingId, "", 100_000L, 0L),
                        new LedgerLine(aliceId, "", 0L, 50_000L)
                )
        );

        assertThatThrownBy(() -> ledgerClient.postTransaction(token, unbalanced))
                .isInstanceOfSatisfying(RestClientResponseException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(400));
    }
    
    @Test
    @DisplayName("postTransaction -> same idempotency key twice -> 409")
    void postTransaction_idempotencyConflict() {
        String aliceId = createAccount("Alice wallet");
        String fundingId = createAccount("Funding account");
        CreateLedgerRequest tx = balancedTx("dup-" + UUID.randomUUID().toString(), fundingId, aliceId);

        ledgerClient.postTransaction(token, tx); // first call succeeds

        assertThatThrownBy(() -> ledgerClient.postTransaction(token, tx))
                .isInstanceOfSatisfying(RestClientResponseException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
    }

    // ---------- Helpers ----------
    
    private CreateAccountRequest newAccount(String name) {
        String number = String.valueOf(1000 + (int) (Math.random() * 9000))
                + UUID.randomUUID().toString().substring(0, 4);
        return new CreateAccountRequest(number, name, AccountType.ASSET, "USD");
    }

    private String createAccount(String name) {
        String response = ledgerClient.createAccount(token, newAccount(name));
        assertThat(response).startsWith("Account created:");
        return response.substring(response.indexOf(':') + 1).trim();
    }

    private static CreateLedgerRequest balancedTx(String idempotencyKey, String debitAccountId,
                                                       String creditAccountId) {
        return new CreateLedgerRequest(
                "Fund Alice",
                idempotencyKey,
                List.of(
                        new LedgerLine(debitAccountId, "", 100_000L, 0L),
                        new LedgerLine(creditAccountId, "", 0L, 100_000L)
                )
        );
    }
    
}