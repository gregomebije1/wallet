package com.gregomebije.wallet.controller;

import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import java.util.Map;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import com.gregomebije.wallet.dto.Models.GatewayWebhookEvent;
import com.gregomebije.wallet.utility.WebhookSignatureVerifier;
import com.gregomebije.wallet.service.WalletService;
import com.gregomebije.wallet.dto.Models.*;

@RestController
@RequestMapping("/api/wallet/v1")
@SecurityRequirement(name = "Bearer Authentication")  
@Tag(name = "Wallet Operations", description = "deposit, transfer, purchase view transactions")   
public class WalletController {

     private final WalletService walletService;
    
    public WalletController(WalletService walletService) 
    { 
        this.walletService = walletService; 
    }

    /*
        POST /wallet/v1/deposits
        Authorization: Bearer user-token
        Idempotency-Key: d0000000-…-0001

        { "wallet_id": "a1000000-…-0001", "amount": 10000, "currency": "USD", "card_token": "tok_4242" }

        202 Accepted
        { "transaction_id": "d0000000-…-0001", "type": "DEPOSIT", "status": "PENDING",
        "amount": 10000, "fee": 300, "total_charged": 10300, "created_at": "2026-11-20T10:15:00Z" }

        -- same request again:  202 Accepted, header Idempotent-Replayed: true, identical body
        -- amount 0:            422 {"error": {"code": "invalid_amount", "message": "amount must be positive"}}
        -- card declined later: the transaction ends FAILED (see GET below), not an error here
    */
    @PostMapping("/deposit")
    @Operation(summary = "Deposit", description = "Deposit money into your wallet")
    public ResponseEntity<DepositResponse> deposit(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody DepositRequest request) {
        return ResponseEntity.ok(walletService.deposit(idempotencyKey, request));
    }
    
    /*
        GET /wallet/v1/transactions/{id} (client polling; a read of wallet_txns).

        GET /wallet/v1/transactions/d0000000-…-0001

        200 OK  (after the charge.captured webhook was processed)
        { "transaction_id": "d0000000-…-0001", "type": "DEPOSIT", "status": "SUCCESS",
        "amount": 10000, "fee": 300, "wallet_id": "a1000000-…-0001" }

        404 Not Found  {"error": {"code": "not_found", "message": "unknown transaction"}}
    */
    @GetMapping("/transactions")
    ResponseEntity<TransactionResponse> transactions(
	    @RequestHeader("X-Idempotency-Key") String key,
        @PathVariable("transactionId") String transactionId) {
        return new ResponseEntity<>(
            walletService.transactions(transactionId),
	        HttpStatus.OK);
    }

    /*
        POST /wallet/v1/transfers (client; Flow B, 4.5). Completes synchronously because both wallets are in the Wallet DB.

        POST /wallet/v1/transfers
        Idempotency-Key: d0000000-…-0002

        { "from_wallet_id": "a1000000-…-0001", "to_wallet_id": "a1000000-…-0002",
        "amount": 2500, "currency": "USD" }

        201 Created
        { "transaction_id": "d0000000-…-0002", "type": "P2P", "status": "SUCCESS", "amount": 2500 }

        422 Unprocessable  (balance too low)
        { "error": {"code": "insufficient_funds", "message": "available 1800, required 2500
    */
    @PostMapping("/transfer")
    ResponseEntity<TransferResponse> transfer(@RequestHeader("X-Idempotency-Key") String key,
            @Valid @RequestBody TransferRequest request) {
        return ResponseEntity.accepted().body(walletService.transfer(request));
    }
    
    /*
        POST /wallet/v1/purchases (client; Flow C, C1). Money is held immediately; the vendor payout completes later.

        POST /wallet/v1/purchases
        Idempotency-Key: d0000000-…-0003

        { "wallet_id": "a1000000-…-0001", "amount": 1000, "currency": "USD",
        "vendor": { "type": "airtime", "reference": "07700900123" } }

        202 Accepted
        { "transaction_id": "d0000000-…-0003", "type": "VAS", "status": "PENDING", "held": 1000 }

        -- later, GET /wallet/v1/transactions/d0000000-…-0003 returns "status": "SUCCESS" or "FAILED"
        422  {"error": {"code": "insufficient_funds", "message": "available 400, required 1000"}}
    */

    @PostMapping("/purchase")
    ResponseEntity<PurchaseResponse> purchase(@RequestHeader("X-Idempotency-Key") String key,
            @Valid @RequestBody PurchaseRequest request) {
        return ResponseEntity.accepted().body(walletService.purchase(request));
    }

    /*
    GET /wallet/v1/balances (reconciler only; compares with the Ledger, 4.8 and 5.2).
    GET /wallet/v1/balances?as_of=now

    200 OK
    { "as_of": "2026-11-20T10:20:00Z",
    "wallets": [ { "wallet_id": "a1000000-…-0001", "available": 8000, "held": 0 },
                { "wallet_id": "a1000000-…-0002", "available": 2500, "held": 0 } ] }
    */
    @PostMapping("/balances/as_of")
    ResponseEntity<WalletBalanceResponse> balances(@RequestHeader("X-Idempotency-Key") String key, @Valid @RequestParam("as_of") String asOf) {
        return ResponseEntity.status(HttpStatus.OK).body(walletService.walletBalances(asOf));
    }
    
  

}



