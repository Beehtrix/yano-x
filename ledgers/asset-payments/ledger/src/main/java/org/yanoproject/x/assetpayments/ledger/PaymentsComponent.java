package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ADR-066 D8 item 4: an {@code asset-payments} component of a composite chain, as its committed profile names it.
 * The payments domain API reads {@value #ACTIVE_PROFILE} to find the component whose scoped query paths
 * ({@code components/<id>/...}) it reads, and the ingress topic a client submits its intents on.
 *
 * <p>The profile is the composite's canonical encoding ({@code CompositeProfileCodec}, schemas 1 and 2): this reads
 * its component descriptors, and from a schema-2 profile the binding IR, whose component names its ingress topic. A
 * component is a payments component when its state and result compatibility id is {@code asset-payments:<version>}
 * (the declarative provider's {@code machineId:version}).
 *
 * @param componentId  the component's id
 * @param ingressTopic the topic its intents are submitted on
 */
record PaymentsComponent(String componentId, String ingressTopic) {
    static final String ACTIVE_PROFILE = "composite/active-profile-v1";
    private static final String COMPATIBILITY = AssetPaymentsContract.STATE_MACHINE_ID + ":";
    /** The declarative compiler's ingress topic when a component names none. */
    static final String DEFAULT_INGRESS_SUFFIX = ".command.v1";
    private static final int MAX_COUNT = 4_096;

    /**
     * The key layout of the chain's one active payments component, read from its committed profile; empty when the
     * chain has no composite profile, or not exactly one payments component.
     */
    static Optional<ProofKeyLayout> layout(DomainQueryService queries, String chainId) {
        AppQueryResult profile;
        try {
            profile = queries.query(chainId, ACTIVE_PROFILE, new byte[0]);
        } catch (AppQueryException unsupported) {
            if (unsupported.code() == AppQueryException.Code.UNSUPPORTED) return Optional.empty();
            throw unsupported;
        }
        List<PaymentsComponent> components = active(profile.payload(), profile.committedHeight());
        return components.size() == 1
                ? Optional.of(ProofKeyLayout.composite(components.getFirst().componentId())) : Optional.empty();
    }

    /** The payments components of {@code canonicalProfile} active at {@code height}, in profile order. */
    static List<PaymentsComponent> active(byte[] canonicalProfile, long height) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(canonicalProfile));
            int schema = in.readInt();
            if (schema != 1 && schema != 2) throw new IllegalArgumentException("unsupported composite profile schema");
            text(in);
            text(in);
            record Descriptor(String id, String compatibility, long from, long until, List<String> topics) { }
            List<Descriptor> descriptors = new ArrayList<>();
            for (int i = count(in); i > 0; i--) {
                String id = text(in);
                text(in);
                text(in);
                String compatibility = text(in);
                long from = in.readLong();
                long until = in.readLong();
                List<String> topics = texts(in);
                texts(in);
                in.readInt();
                descriptors.add(new Descriptor(id, compatibility, from, until, topics));
            }
            for (int i = count(in); i > 0; i--) {
                text(in);
                text(in);
                if (schema == 1) text(in);
                else texts(in);
                in.readLong();
                in.readLong();
                for (int p = count(in); p > 0; p--) {
                    text(in);
                    text(in);
                    in.readLong();
                }
                in.readInt();
            }
            for (int i = count(in); i > 0; i--) {
                text(in);
                text(in);
                text(in);
            }
            in.readInt();
            in.readInt();
            in.readInt();
            BindingIrV1 ir = null;
            if (schema == 2) {
                int size = count(in);
                byte[] bytes = in.readNBytes(size);
                if (bytes.length != size) throw new IllegalArgumentException("truncated binding IR");
                ir = BindingIrV1.decode(bytes);
            }
            List<PaymentsComponent> out = new ArrayList<>();
            for (Descriptor descriptor : descriptors) {
                if (!descriptor.compatibility().startsWith(COMPATIBILITY) || descriptor.from() > height
                        || (descriptor.until() != 0 && height >= descriptor.until())) {
                    continue;
                }
                out.add(new PaymentsComponent(descriptor.id(), ingress(ir, descriptor.id(), descriptor.topics())));
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException malformed) {
            throw new IllegalArgumentException("the chain's composite profile does not decode", malformed);
        }
    }

    /**
     * The component's ingress topic: the binding IR's, else the ledger's own intent topic when the component owns it,
     * else the compiler's default {@code <componentId>.command.v1}.
     */
    private static String ingress(BindingIrV1 ir, String componentId, List<String> topics) {
        if (ir != null) {
            for (BindingIrV1.Component component : ir.components()) {
                if (component.id().equals(componentId)) return component.ingressTopic();
            }
        }
        if (topics.contains(AssetPaymentsContract.INTENT_TOPIC)) return AssetPaymentsContract.INTENT_TOPIC;
        return componentId + DEFAULT_INGRESS_SUFFIX;
    }

    private static int count(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > MAX_COUNT * 16) throw new IllegalArgumentException("composite profile count");
        return count;
    }

    private static List<String> texts(DataInputStream in) throws IOException {
        int count = count(in);
        if (count > MAX_COUNT) throw new IllegalArgumentException("composite profile list");
        List<String> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) values.add(text(in));
        return values;
    }

    private static String text(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > in.available()) throw new IllegalArgumentException("composite profile text");
        return new String(in.readNBytes(size), StandardCharsets.UTF_8);
    }
}
