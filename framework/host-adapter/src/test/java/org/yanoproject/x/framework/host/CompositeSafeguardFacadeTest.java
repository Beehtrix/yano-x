package org.yanoproject.x.framework.host;

import org.junit.jupiter.api.Test;
import org.yanoproject.api.plugin.spi.PluginCallbackScope;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.MessageCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.ConfigurationDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.EventDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-066 D8 (Codex N1, N2): a catalog-loaded state machine keeps its after-commit event descriptors, its custody flag
 * and its effect need through the host's plugin facades, so a composite built from installed plugins checks them.
 */
class CompositeSafeguardFacadeTest {
    @Test
    void theCatalogFacadeForwardsAfterCommitEventsCustodyAndEffectNeeds() {
        AppStateMachineProvider installed = new AppLedgerKindBindings.StateMachine().facade(new Provider(), new Scope());
        AppStateMachine machine = installed.create(new AppStateMachineContext() {
            @Override public String chainId() { return "chain"; }
            @Override public Map<String, String> settings() { return Map.of(); }
        });
        assertThat(machine.retainsCustody()).isTrue();
        assertThat(machine.requiredEffectsPerBlock()).isEqualTo(1);
        TransitionKernel<?, ?> kernel = machine.transitionKernel().orElseThrow();
        assertThat(kernel.afterCommitEvents()).extracting(EventDescriptor::eventId)
                .containsExactly("vault.deposit.recorded.v1");
        assertThat(kernel.events()).isEmpty();
    }

    /** An identity callback scope, as the catalog's scope behaves for a trusted in-process bundle. */
    private static final class Scope implements PluginCallbackScope {
        @Override public String bundleId() { return "test.bundle"; }
        @Override public String selector() { return "vault"; }
        @Override public ClassLoader loader() { return getClass().getClassLoader(); }
        @Override public <T, X extends Throwable> T call(Callback<T, X> callback) throws X { return callback.get(); }
        @Override public <X extends Throwable> void run(Action<X> action) throws X { action.run(); }
        @Override public <X extends Throwable> void runCleanup(Action<X> action) throws X { action.run(); }
        @Override public <T> T activation(String action, Supplier<T> supplier) { return supplier.get(); }
        @Override public <T> T product(T product, UnaryOperator<T> wrap) { return wrap.apply(product); }
        @Override public <T> List<T> products(List<T> products, UnaryOperator<T> wrap) {
            return products.stream().map(wrap).toList();
        }
    }

    private static final class Provider implements AppStateMachineProvider {
        @Override public String id() { return "vault"; }
        @Override public AppStateMachine create() { return new Vault(); }
        @Override public AppStateMachine create(AppStateMachineContext context) { return new Vault(); }
    }

    private static final class Vault implements AppStateMachine {
        @Override public String id() { return "vault"; }
        @Override public boolean retainsCustody() { return true; }
        @Override public int requiredEffectsPerBlock() { return 1; }
        @Override public Optional<TransitionKernel<?, ?>> transitionKernel() { return Optional.of(new Kernel()); }
        @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                                    AppEffectEmitter effects) { }
    }

    private static final class Kernel implements TransitionKernel<byte[], Boolean> {
        @Override public MessageCodec<byte[]> codec() {
            return new MessageCodec<>() {
                @Override public byte[] encode(byte[] value) { return value.clone(); }
                @Override public byte[] decode(byte[] body) { return body.clone(); }
                @Override public Class<byte[]> type() { return byte[].class; }
            };
        }
        @Override public Boolean facts(byte[] command, TransitionContext context, AppStateReader state) {
            return true;
        }
        @Override public TransitionDecision decide(byte[] command, TransitionContext context, Boolean facts) {
            return TransitionDecision.reject("NONE", "");
        }
        @Override public List<CommandDescriptor> commands() {
            return List.of(new CommandDescriptor("raw", CommandDescriptor.Layout.RAW_BYTES, 0, List.of()));
        }
        @Override public List<EventDescriptor> events() { return List.of(); }
        @Override public List<EventDescriptor> afterCommitEvents() {
            return List.of(new EventDescriptor("vault.deposit.recorded.v1", List.of(new CommandDescriptor.Field(
                    "amount", TransitionScalars.Type.INTEGER, true, CommandDescriptor.Role.DATA))));
        }
        @Override public ConfigurationDescriptor configuration() { return ConfigurationDescriptor.empty(); }
    }
}
