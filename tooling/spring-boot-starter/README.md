# Yano App-Chain Spring Boot Starter

Spring Boot auto-configuration for the Yano app-chain client SDK.

This module provides:

- auto-configured `AppChainClient`
- `AppChainTemplate`
- `StdlibAppChainClient` and `StdlibAppChainTemplate` for the four stock
  standard-library state machines
- `@AppChainListener(topic = "...")` for SSE consumption

It is client-side sugar over `appchain-client`; it does not run a Yano node.

See also:

- [App-chain client README](../../sdk/client/README.md)
- [ADR-006 E1.4](../../adr/app-layer/006-appchain-enterprise-extensions-and-zk.md)

## Configuration

```properties
yano.appchain.client.base-url=http://localhost:7070/api/v1
yano.appchain.client.chain-id=orders-chain
yano.appchain.client.api-key=secret
yano.appchain.client.connect-timeout-seconds=10
```

`chain-id` is optional when the target node hosts exactly one app chain.
`api-key` is only needed when the node enables app-chain REST API-key auth.

## Template Usage

```java
import org.yanoproject.x.spring.AppChainTemplate;
import org.springframework.stereotype.Service;

@Service
class Orders {
    private final AppChainTemplate appChain;

    Orders(AppChainTemplate appChain) {
        this.appChain = appChain;
    }

    String submit(String orderJson) {
        return appChain.send("orders", orderJson);
    }
}
```

## Listener Usage

```java
import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.spring.AppChainListener;
import org.springframework.stereotype.Component;

@Component
class OrderListener {

    @AppChainListener(topic = "orders")
    void onOrder(AppChainClient.StreamedMessage message) {
        System.out.println(message.messageId());
    }
}
```

Listeners take exactly one parameter: `AppChainClient.StreamedMessage` (the full
envelope), `byte[]` (the raw body), or `String` (the body as UTF-8). An
unsupported signature fails fast at application startup.

## Typed stock-machine usage

```java
@Service
class Credits {
    private final StdlibAppChainTemplate appChain;

    Credits(StdlibAppChainTemplate appChain) {
        this.appChain = appChain;
    }

    String mint(String account, long amount) {
        return appChain.mint(account, BigInteger.valueOf(amount));
    }
}
```

The template also exposes typed key/value, approval, balance, and document
trail reads. Reads decode only locally verified MPF inclusion proofs.

## Proof Verification

```java
var consistent = appChain.verifiedMessageProof(messageIdHex);           // against the node's own root
var accepted = appChain.verifiedMessageProof(messageIdHex, trustContext); // against a root you trust
```

A message is proven by its path to its block's `messagesRoot` and the proof of
that block's entry (ADR-071), checked with `MessageProofVerifier`; the result is
empty when the message is not finalized on the node. `verifiedProof(...)` and
`verifiedMessageProof(...)` throw if the node's answers fail local verification.

## Test

```bash
./gradlew :tooling:spring-boot-starter:test
```

## Notes

- This starter does not configure or secure the Yano node.
- It is intended for application services that consume an already running Yano
  app-chain REST/SSE endpoint.
