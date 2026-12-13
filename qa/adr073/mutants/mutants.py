"""ADR-073 mutants: each removes or breaks one rule; the named tests must fail."""
E = 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppChainEngine.java'
R = 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/FixedLeaderRule.java'
G = 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/ConsensusProfileGuard.java'
C = 'framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/AppChainConsensusProfileCommitment.java'
S = 'framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppLedgerStore.java'
DR = 'tooling/deployment/src/main/java/org/yanoproject/x/deployment/DeploymentRenderer.java'
SA = 'tooling/deployment/src/main/java/org/yanoproject/x/deployment/ShowcaseAuthenticatedMapConfig.java'
TG = 'fixtures/governed-recipes/src/main/java/org/yanoproject/x/trust/profile/TrustRegistryGenesis.java'
CS = 'framework/config/src/main/java/org/yanoproject/x/framework/config/AppChainConfigSemantics.java'
CORE = ':framework:core:test'
API = ':framework:api:test'
CONFIG = ':framework:config:test'
DEPLOY = ':tooling:deployment:test'
RECIPES = ':fixtures:governed-recipes:test'
STDLIB = ':state-machines:stdlib:test'

LEADER_CALL = '''            return FixedLeaderRule.leader(members, fixedProposerHex, parent == null ? null : parent.proposerHex(),
                    height, view, handBackInterval);'''

MUTANTS = [
    dict(id='M1', inv='I1', what='s from node-local memory (the leader of the last view this member installed), '
         'not from the parent header',
         edits=[(E, LEADER_CALL, '''            return FixedLeaderRule.leader(members, fixedProposerHex, parent == null ? null : mutantLocalSticky,
                    height, view, handBackInterval);'''),
                (E, '''    private volatile ParentHeader tipParentCache;
''', '''    private volatile ParentHeader tipParentCache;
    private volatile String mutantLocalSticky;
'''),
                (E, '''        currentView = certificate.targetView();
        currentJustification = encoded.clone();''', '''        currentView = certificate.targetView();
        mutantLocalSticky = leaderFor(certificate.height(), certificate.targetView());
        currentJustification = encoded.clone();''')],
         tests=[(CORE, 'StickyViewRestoreTest'), (CORE, 'StickyViewHandBackTest')]),
    dict(id='M2', inv='I2', what="s from the parent's finality certificate view (M[idx(F) + cert view]), which "
         "differs between members", edits=[(E, '''        ParentHeader fresh = new ParentHeader(AppBlockCodec.blockHash(tip),
                HexUtil.encodeHexString(tip.proposer()).toLowerCase(Locale.ROOT));''', '''        List<String> sorted = sortedMembersAt(tip.height() + 1);
        String mutant = sorted.get((sorted.indexOf(fixedProposerHex)
                + (int) tip.cert().certifyingView(tip.view())) % sorted.size());
        ParentHeader fresh = new ParentHeader(AppBlockCodec.blockHash(tip), mutant);''')],
         tests=[(CORE, 'StickyViewHandBackTest'), (CORE, 'StickyViewCascadeTest')]),
    dict(id='M3', inv='I3', what='the r1 form at a hand-back height: F at view 0, then the walk from s (F twice in '
         'n + 1 views)', edits=[(R, '''        List<String> order = order(sortedMembers, fixedProposer, parentProposer, height, interval);
        return order.get((int) Math.floorMod(view, (long) order.size()));''', '''        List<String> order = order(sortedMembers, fixedProposer, parentProposer, height, interval);
        String sticky = stickyLeader(sortedMembers, fixedProposer, parentProposer);
        if (handBack(height, interval) && !sticky.equals(fixedProposer) && view > 0) {
            int start = sortedMembers.indexOf(sticky);
            return sortedMembers.get((int) ((start + view - 1) % sortedMembers.size()));
        }
        return order.get((int) Math.floorMod(view, (long) order.size()));''')],
         tests=[(CORE, 'FixedLeaderRuleTest')]),
    dict(id='M4', inv='I4', what='with s = F, the order starts at M[0] instead of at F',
         edits=[(R, '''        int start = sortedMembers.indexOf(sticky);
        List<String> order = new ArrayList<>(size);''', '''        int start = sticky.equals(fixedProposer) ? 0 : sortedMembers.indexOf(sticky);
        List<String> order = new ArrayList<>(size);''')],
         tests=[(CORE, 'FixedLeaderRuleTest')]),
    dict(id='M5', inv='I5', what='no hand-back', edits=[(R, '''    static boolean handBack(long height, long interval) {
        return height % interval == 0;''', '''    static boolean handBack(long height, long interval) {
        return false;''')], tests=[(CORE, 'FixedLeaderRuleTest'), (CORE, 'StickyViewHandBackTest')]),
    dict(id='M6', inv='I6', what="today's rule: F leads view 0 at every height", edits=[(R, '''        return parentProposer != null && sortedMembers.contains(parentProposer) ? parentProposer : fixedProposer;''',
         '''        return fixedProposer;''')], tests=[(CORE, 'FixedLeaderRuleTest'), (CORE, 'StickyViewHandBackTest')]),
    dict(id='M7', inv='I7', what='the profile digest (so the consensus context) ignores the sequencer binding',
         edits=[(C, '''    public static byte[] digest(AppChainConsensusProfile profile) {
        return digest(encode(profile));''', '''    public static byte[] digest(AppChainConsensusProfile profile) {
        return digest(encode(profile.withSequencer("", "")));''')],
         tests=[(CORE, 'StickyViewProfileTest'), (API, 'AppChainConsensusProfileCommitmentTest')]),
    dict(id='M8', inv='I8', what='the historical leader check (catch-up and re-proposal origin) is kept',
         edits=[(E, '''        if (block.view() == 0) {
            return block.justification().length == 0;
        }
        if (block.justification().length == 0) {
            return false;
        }''', '''        if (block.view() == 0) {
            return block.justification().length == 0 && (usesCustomSequencerMode()
                    || HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(leaderFor(block.height(), 0)));
        }
        if (block.justification().length == 0 || !usesCustomSequencerMode()
                && !HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(
                leaderFor(block.height(), block.view()))) {
            return false;
        }''')], tests=[(CORE, 'StickyViewHistoryTest')]),
    dict(id='M9', inv='I9', what='the sticky leader is also persisted under a metadata key',
         edits=[(E, '''        tipParentCache = fresh;
        return fresh;''', '''        tipParentCache = fresh;
        ledger.metaPutBytes("consensus_sticky_leader", fresh.proposerHex().getBytes(StandardCharsets.UTF_8));
        return fresh;''')], tests=[(CORE, 'StickyViewRestoreTest')]),
    dict(id='M10', inv='I10', what='a parent proposer that left falls back to M[0], not F',
         edits=[(R, '''        return parentProposer != null && sortedMembers.contains(parentProposer) ? parentProposer : fixedProposer;''',
         '''        return parentProposer == null ? fixedProposer
                : sortedMembers.contains(parentProposer) ? parentProposer : sortedMembers.getFirst();''')],
         tests=[(CORE, 'FixedLeaderRuleTest'), (CORE, 'StickyViewGovernanceTest')]),
    dict(id='M11', inv='I11', what='the retained-store check ignores the sequencer binding of the marker',
         edits=[(G, '''        if (!Arrays.equals(canonicalBytes, observed.get())) {''', '''        byte[] unbound = AppChainConsensusProfileCommitment.encode(profile.withSequencer("", ""));
        byte[] seen = observed.get();
        int tail = 2 + profile.sequencerMode().length() + profile.fixedProposer().length() / 2;
        if (!Arrays.equals(Arrays.copyOf(unbound, unbound.length - 2),
                Arrays.copyOf(seen, Math.max(0, seen.length - tail)))) {''')],
         tests=[(CORE, 'StickyViewProfileTest')]),
    dict(id='M12', inv='D6', what='the #155 hold judges the next height against the committed tip, not the held '
         'parent', edits=[(E, '''        ParentHeader parent = heldParent(block.height() - 1, block.prevHash());
        if (parent == null) {''', '''        ParentHeader parent = heldParent(block.height() - 1, block.prevHash()) == null ? null : tipParent();
        if (parent == null) {''')], tests=[(CORE, 'StickyViewProposalTest')]),
    dict(id='M13', inv='D9', what='no check of retained height-1 consensus records at tip 0',
         edits=[(G, '''        if (ledger.tipHeight() != 0) {
            return;
        }
        List<String> mismatched''', '''        if (ledger.tipHeight() >= 0) {
            return;
        }
        List<String> mismatched''')], tests=[(CORE, 'StickyViewProfileTest')]),
    dict(id='M14', inv='D9', what="the installed view's NewView is not counted among the checked records",
         edits=[(G, '''        if (key.equals(CURRENT_JUSTIFICATION)) {
            return CertifiedConsensusCodec.decodeNewView(value).contextDigest();
        }''', '''        if (key.equals(CURRENT_JUSTIFICATION)) {
            return null;
        }''')], tests=[(CORE, 'StickyViewProfileTest')]),
    dict(id='M15', inv='D1/D4', what='s as an index (the parent proposer\'s position in M(h - 1)) instead of a key',
         edits=[(E, LEADER_CALL, '''            String keyed = parent == null ? null : parent.proposerHex();
            List<String> before = sortedMembersAt(height - 1);
            String indexed = keyed == null || !before.contains(keyed) || before.indexOf(keyed) >= members.size()
                    ? keyed : members.get(before.indexOf(keyed));
            return FixedLeaderRule.leader(members, fixedProposerHex, indexed, height, view, handBackInterval);''')],
         tests=[(CORE, 'StickyViewGovernanceTest')]),
    dict(id='M16', inv='D9 genesis', what='the deployment renderer hands the genesis generator the first validator '
         'in the fixed mode, not the selected proposer',
         edits=[(DR, '''                "fixed".equals(document.sequencerMode()) ? document.sequencerProposerPublicKey() : ""));''',
                 '''                "fixed".equals(document.sequencerMode())
                        ? validators.getFirst().memberPublicKey() : ""));''')],
         tests=[(DEPLOY, 'DeploymentRendererTest')]),
    dict(id='M17', inv='D9 genesis', what='the showcase MPF/JMT genesis is built with the first member as proposer '
         'and without the mode',
         edits=[(SA, '''                .proposerKeyHex(proposer)
                .threshold(threshold)
                .blockIntervalMs(1_000)
                .stateMachineId(AuthenticatedMapContract.STATE_MACHINE_ID)
                .pluginSettings(Map.of("membership.mode", "governed", "sequencer.mode", sequencerMode))''',
                 '''                .proposerKeyHex(normalizedMembers.getFirst())
                .threshold(threshold)
                .blockIntervalMs(1_000)
                .stateMachineId(AuthenticatedMapContract.STATE_MACHINE_ID)
                .pluginSettings(Map.of("membership.mode", "governed"))''')],
         tests=[(DEPLOY, 'ShowcaseAuthenticatedMapConfigTest')]),
    dict(id='M18', inv='D9 genesis', what='the governed-recipe (trust, DPP, feed) genesis is built with the first '
         'member as proposer and without the mode',
         edits=[(TG, '''                .proposerKeyHex(proposer)
                .threshold(threshold)
                .blockIntervalMs(BLOCK_INTERVAL_MS)
                .stateMachineId(AuthenticatedMapContract.STATE_MACHINE_ID)
                .pluginSettings(Map.of("membership.mode", "governed", "sequencer.mode", sequencerMode))''',
                 '''                .proposerKeyHex(normalized.getFirst())
                .threshold(threshold)
                .blockIntervalMs(BLOCK_INTERVAL_MS)
                .stateMachineId(AuthenticatedMapContract.STATE_MACHINE_ID)
                .pluginSettings(Map.of("membership.mode", "governed"))''')],
         tests=[(RECIPES, 'TrustRegistryGenesisTest'), (STDLIB, 'GovernedGenesisSequencerRuntimeTest')]),
    dict(id='M19', inv='D9 records', what='a member writes its vote lock and the locked envelope in two writes',
         edits=[(E, '''                ledger.putVoteLockWithEnvelope(block.height(), round.view, blockHash,
                        ConsensusCodec.encodeEnvelope(envelope));''',
                 '''                ledger.putVoteLock(block.height(), round.view, blockHash);
                ledger.putVoteLockEnvelope(block.height(), ConsensusCodec.encodeEnvelope(envelope));''')],
         tests=[(CORE, 'AppChainEngineConsensusHardeningTest')]),
    dict(id='M20', inv='D9 config', what='startup does not check that the fixed proposer is a member',
         edits=[(CS, '''        validateFixedProposer(config, members);
''', '')],
         tests=[(CONFIG, 'AppChainConfigParserTest')]),
]
