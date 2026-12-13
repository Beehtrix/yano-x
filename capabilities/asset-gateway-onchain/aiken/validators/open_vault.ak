//// ADR-065 open asset vault (D3, D4, D14), Aiken backend: one vault script,
//// fixed at genesis, that holds any native token in per-asset lanes.
////
//// The same validator as the julc `OpenVaultValidator`
//// (`src/main/java/org/yanoproject/x/assets/onchain/OpenVaultValidator.java`),
//// rule for rule; `OpenVaultBackendDifferentialTest` runs both on the same
//// script contexts (I53). A deployment selects one backend with
//// `open-vault-backend`.
////
//// Parameters, in the julc order: `AssetVaultValidator`'s without the asset
//// and the vault ordinal (the lane ordinal 1 is a constant), then the exit
//// delegate's hash `e` (derived first, D14).
////
//// Redeemers (D3): 0 `Settle(claims, shard_index, lane)`, 1 `Exit(exits,
//// status_proof, shard_index, lane)`, 2 `SweepExit` (no lane), 3
//// `AcceptCosigned(lane)`, 4 `AcceptProved(proofs, lane)`, 5 `RefundAbsent`,
//// 6 `RefundUncredited`, 7 `BalanceExit(..., lane)`, 8 `Consolidate(lane)`,
//// 9 `Follow` (never an action), 10 `RefundReleased(proof)`. The EXIT-only
//// actions 5 to 8 are delegated: this script requires the exit-mode thread
//// in `EXIT`, exactly one withdrawal, of `Script(e)`, and its redeemer
//// `DelegatedActionV1(own_hash, action)`; `e` runs their rules.
////
//// The redeemer, datums, proofs, values and addresses are read from their
//// Plutus Data positionally, as the julc script reads them.

use aiken/builtin
use cardano/transaction.{Input, OutputReference, Transaction}
use yano_x/anchor
use yano_x/codec
use yano_x/gateway_tx.{asset_of, inline_datum, lovelace_of}
use yano_x/open_vault as ov
use yano_x/state_proof

validator open_vault(
  gateway_domain_id: ByteArray,
  address_network_id: Int,
  anchor_thread_policy_id: ByteArray,
  anchor_thread_asset_name: ByteArray,
  anchor_script_hash: ByteArray,
  chain_genesis_id: ByteArray,
  application_id: ByteArray,
  commitment_profile_id: ByteArray,
  format_fingerprint: ByteArray,
  shard_thread_policy_id: ByteArray,
  exit_mode_thread_policy_id: ByteArray,
  exit_mode_script_hash: ByteArray,
  claim_key_prefix: ByteArray,
  deposit_key_prefix: ByteArray,
  _exit_key_prefix: ByteArray,
  domain_status_key: ByteArray,
  max_settle_batch: Int,
  max_exit_batch: Int,
  continuation_floor: Int,
  exit_delay_floor_ms: Int,
  exit_delay_ceiling_ms: Int,
  max_pause_ms: Int,
  exit_delegate_hash: ByteArray,
) {
  spend(
    _datum: Option<Data>,
    redeemer: Data,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    let own = own_input(self.inputs, own_ref)
    let own_hash = codec.payment_script_hash(own.output.address)
    let lead = first_vault_input(self.inputs, own_hash)
    if own_ref != lead.output_reference {
      let lead_redeemer =
        gateway_tx.spend_redeemer(self.redeemers, lead.output_reference)
      let lead_tag = builtin.unconstr_index(lead_redeemer)
      and {
        lead_tag != 9,
        lead_tag <= 10,
        or {
          builtin.equals_data(redeemer, builtin.constr_data(9, [])),
          builtin.equals_data(redeemer, lead_redeemer),
        },
      }
    } else {
      let mode =
        gateway_tx.exit_mode_datum(
          self.reference_inputs,
          exit_mode_thread_policy_id,
          exit_mode_script_hash,
        )
      let mode_tag = builtin.unconstr_index(mode)
      let tag = builtin.unconstr_index(redeemer)
      if !ov.arity_valid(redeemer, tag) {
        False
      } else if tag >= 5 && tag <= 8 {
        // D14 / V24: e runs the EXIT-only actions, under a redeemer that
        // mirrors this one.
        mode_tag == 1 && delegated(self, own_hash, redeemer, exit_delegate_hash)
      } else {
        let vaults = ov.vault_inputs(self.inputs, own_hash)
        let mint: Data = self.mint
        let normal = mode_tag == 0
        let fields = builtin.unconstr_fields(redeemer)
        // The pinned anchor, read as a v2 datum (V1), where julc reads it.
        let anchor_state =
          fn() {
            when
              anchor.accepted_anchor_state_in(
                self.reference_inputs,
                anchor_thread_policy_id,
                anchor_thread_asset_name,
                anchor_script_hash,
                chain_genesis_id,
                application_id,
                commitment_profile_id,
                format_fingerprint,
              )
            is {
              Some(state) ->
                if state.version == 2 {
                  Some(state)
                } else {
                  None
                }
              None -> None
            }
          }
        // The proved `DomainStatusV1` within the pinned delay bounds, or
        // status -1.
        let proved_status =
          fn(proof: Data, root: ByteArray) {
            let pf = builtin.unconstr_fields(proof)
            let Pair(status, exit_delay_ms) =
              codec.domain_status(
                builtin.un_b_data(builtin.head_list(builtin.tail_list(pf))),
              )
            if and {
              builtin.equals_bytearray(
                builtin.un_b_data(builtin.head_list(pf)),
                domain_status_key,
              ),
              status >= 0,
              exit_delay_ms >= exit_delay_floor_ms,
              exit_delay_ms <= exit_delay_ceiling_ms,
              exit_delay_floor_ms >= 21600000,
              exit_delay_ceiling_ms <= 2592000000,
              max_pause_ms >= 259200000,
              max_pause_ms <= 2592000000,
              state_proof.verify_inclusion(proof, root),
            } {
              Pair(status, exit_delay_ms)
            } else {
              Pair(-1, 0)
            }
          }
        // Payouts, continuation and inserts (V4-V8, V10, V19, V23).
        let payouts =
          fn(
            claims: List<Data>,
            shard_index: Int,
            policy: ByteArray,
            name: ByteArray,
          ) {
            let outputs = self.outputs
            let count = length(claims)
            let lane = ov.lane_id(gateway_domain_id, policy, name)
            and {
              count < ov.outputs_length(outputs),
              claims_paid(
                claims,
                outputs,
                shard_index,
                policy,
                name,
                address_network_id,
              ),
              ov.vaults_accepted(gateway_domain_id, vaults, lane),
              ov.foreign_inputs(self.inputs, own_hash, shard_thread_policy_id) == 1,
              builtin.equals_bytearray(
                ov.shard_inserts(
                  self,
                  shard_thread_policy_id,
                  shard_index,
                  own_hash,
                ),
                joined_ids(claims),
              ),
              ov.continuation_valid(
                gateway_domain_id,
                outputs,
                count,
                own_hash,
                vaults,
                policy,
                name,
                sum_field(claims, 2),
                sum_field(claims, 3),
                ids_data(claims),
                False,
                continuation_floor,
              ),
            }
          }
        // Accept: deposit-shaped inputs of the lane merge into
        // `LaneContinuationV1(laneId, [])` (V19, V25).
        let accept_shape =
          fn(policy: ByteArray, name: ByteArray) {
            and {
              deposits_shaped(
                gateway_domain_id,
                vaults,
                ov.lane_id(gateway_domain_id, policy, name),
              ),
              ov.merge_valid(
                gateway_domain_id,
                self,
                own_hash,
                vaults,
                policy,
                name,
                shard_thread_policy_id,
              ),
            }
          }
        and {
          mode_tag <= 1,
          ov.exact_addresses(vaults, own_hash),
          self.certificates == [],
          self.withdrawals == [],
          !gateway_tx.contains_policy(mint, shard_thread_policy_id),
          if tag == 0 {
            // Settle (V9).
            let lane = lane_fields(field(fields, 2))
            let policy = builtin.un_b_data(builtin.head_list(lane))
            and {
              normal,
              ov.lane_valid(field(fields, 2)),
              {
                let name = builtin.un_b_data(field(lane, 1))
                let claims = builtin.un_list_data(builtin.head_list(fields))
                let count = length(claims)
                let state = anchor_state()
                and {
                  count >= 1,
                  count <= max_settle_batch,
                  count <= 64,
                  when state is {
                    Some(a) ->
                      anchor.signed_by_threshold(self.extra_signatories, a)
                    None -> False
                  },
                  user_withdrawals_only(claims),
                  payouts(
                    claims,
                    builtin.un_i_data(field(fields, 1)),
                    policy,
                    name,
                  ),
                }
              },
            }
          } else if tag == 1 {
            // Exit (V1-V3).
            let lane = lane_fields(field(fields, 3))
            let policy = builtin.un_b_data(builtin.head_list(lane))
            ov.lane_valid(field(fields, 3)) && {
              let name = builtin.un_b_data(field(lane, 1))
              let lane_id = ov.lane_id(gateway_domain_id, policy, name)
              let exits = builtin.un_list_data(builtin.head_list(fields))
              let count = length(exits)
              let claims = claims_of(exits)
              if or {
                count < 1,
                count > max_exit_batch,
                count > 64,
                !payouts(
                  claims,
                  builtin.un_i_data(field(fields, 2)),
                  policy,
                  name,
                ),
              } {
                False
              } else if mode_tag == 1 {
                claims_proved(
                  exits,
                  lane_id,
                  policy,
                  name,
                  gateway_tx.frozen_root(mode),
                  -1,
                  0,
                  0,
                  max_pause_ms,
                  claim_key_prefix,
                )
              } else {
                when anchor_state() is {
                  None -> False
                  Some(state) -> {
                    let root = state.state_root
                    let Pair(status, exit_delay_ms) =
                      proved_status(field(fields, 1), root)
                    status >= 0 && claims_proved(
                      exits,
                      lane_id,
                      policy,
                      name,
                      root,
                      status,
                      exit_delay_ms,
                      gateway_tx.finite_lower_bound(self.validity_range),
                      max_pause_ms,
                      claim_key_prefix,
                    )
                  }
                }
              }
            }
          } else if tag == 2 {
            // SWEEP_UNATTRIBUTED (059-D8d, D11), the id from the value (V20).
            normal && when anchor_state() is {
              None -> False
              Some(state) ->
                when vaults is {
                  [swept] -> {
                    let root = state.state_root
                    let value: Data = swept.output.value
                    let vault_id = ov.lane_of(gateway_domain_id, value)
                    let claim_id = builtin.un_b_data(builtin.head_list(fields))
                    let recipient = builtin.un_b_data(field(fields, 1))
                    let assets = builtin.un_list_data(field(fields, 4))
                    let Pair(status, exit_delay_ms) =
                      proved_status(field(fields, 6), root)
                    let vault_lovelace = lovelace_of(value)
                    let asset_value =
                      builtin.append_bytearray(
                        codec.head(4, length(assets)),
                        swept_assets(assets, value),
                      )
                    let withdrawal_key =
                      codec.out_ref_cbor(
                        swept.output_reference.transaction_id,
                        swept.output_reference.output_index,
                      )
                    let proof = field(fields, 5)
                    expect [payout, ..] = self.outputs
                    let payout_address: Data = payout.address
                    let reserved_at_ms = builtin.un_i_data(field(fields, 3))
                    let shard_index = builtin.un_i_data(field(fields, 8))
                    and {
                      builtin.length_of_bytearray(claim_id) == 32,
                      builtin.index_bytearray(claim_id, 31) % 16 == shard_index,
                      status == 0,
                      reserved_at_ms + exit_delay_ms <= gateway_tx.finite_lower_bound(
                        self.validity_range,
                      ),
                      builtin.length_of_bytearray(
                        ov.custody_lane(
                          gateway_domain_id,
                          inline_datum(swept.output),
                          value,
                        ),
                      ) == 0,
                      length(assets) + 1 == value_entries(
                        builtin.un_map_data(value),
                      ),
                      builtin.equals_bytearray(
                        claim_id,
                        codec.claim_id(
                          gateway_domain_id,
                          vault_id,
                          1,
                          withdrawal_key,
                          recipient,
                          asset_value,
                          vault_lovelace,
                          builtin.un_i_data(field(fields, 7)),
                        ),
                      ),
                      builtin.equals_bytearray(
                        builtin.un_b_data(
                          builtin.head_list(builtin.unconstr_fields(proof)),
                        ),
                        builtin.append_bytearray(claim_key_prefix, claim_id),
                      ),
                      builtin.equals_bytearray(
                        builtin.un_b_data(
                          builtin.head_list(
                            builtin.tail_list(builtin.unconstr_fields(proof)),
                          ),
                        ),
                        codec.claim_leaf(
                          claim_id,
                          vault_id,
                          1,
                          asset_value,
                          vault_lovelace,
                          recipient,
                          builtin.un_i_data(field(fields, 2)),
                          reserved_at_ms,
                        ),
                      ),
                      state_proof.verify_inclusion(proof, root),
                      ov.native_assets_kept(payout.value, value),
                      builtin.length_of_bytearray(
                        ov.payment_key_hash(payout_address),
                      ) == 28,
                      builtin.equals_bytearray(
                        codec.address_bytes(payout_address, address_network_id),
                        recipient,
                      ),
                      builtin.equals_data(
                        inline_datum(payout),
                        builtin.constr_data(4, [builtin.b_data(claim_id)]),
                      ),
                      ov.foreign_inputs(
                        self.inputs,
                        own_hash,
                        shard_thread_policy_id,
                      ) == 1,
                      gateway_tx.outputs_with_credential(self.outputs, own_hash) == 0,
                      builtin.equals_bytearray(
                        ov.shard_inserts(
                          self,
                          shard_thread_policy_id,
                          shard_index,
                          own_hash,
                        ),
                        claim_id,
                      ),
                    }
                  }
                  _ -> False
                }
            }
          } else if tag == 3 {
            // AcceptCosigned.
            let lane = lane_fields(builtin.head_list(fields))
            let policy = builtin.un_b_data(builtin.head_list(lane))
            and {
              normal,
              ov.lane_valid(builtin.head_list(fields)),
              accept_shape(policy, builtin.un_b_data(field(lane, 1))),
              when anchor_state() is {
                Some(a) -> anchor.signed_by_threshold(self.extra_signatories, a)
                None -> False
              },
            }
          } else if tag == 4 {
            // AcceptProved: proof i shows `deposit/<DepositId of vault input
            // i> = CREDITED` under `frozenRoot` in EXIT, else the anchor's
            // root.
            let lane = lane_fields(field(fields, 1))
            let policy = builtin.un_b_data(builtin.head_list(lane))
            ov.lane_valid(field(fields, 1)) && {
              let name = builtin.un_b_data(field(lane, 1))
              and {
                accept_shape(policy, name),
                deposits_proved(
                  gateway_domain_id,
                  builtin.un_list_data(builtin.head_list(fields)),
                  vaults,
                  ov.lane_id(gateway_domain_id, policy, name),
                  if mode_tag == 1 {
                    gateway_tx.frozen_root(mode)
                  } else {
                    when anchor_state() is {
                      Some(state) -> state.state_root
                      None -> #""
                    }
                  },
                  deposit_key_prefix,
                ),
              }
            }
          } else if tag == 10 {
            // RefundReleased (V22): NORMAL, the record UNCREDITED(RELEASED)
            // under the anchor root, the id from the value (V20).
            and {
              normal,
              ov.refund_shape_valid(
                self,
                own_hash,
                vaults,
                shard_thread_policy_id,
                address_network_id,
              ),
              when anchor_state() is {
                None -> False
                Some(state) -> {
                  expect [deposit, ..] = vaults
                  let proof = builtin.head_list(fields)
                  let value: Data = deposit.output.value
                  and {
                    ov.deposit_record_proved(
                      proof,
                      ov.deposit_id_of(gateway_domain_id, deposit),
                      ov.lane_of(gateway_domain_id, value),
                      state.state_root,
                      1,
                      deposit_key_prefix,
                    ),
                    ov.deposit_reason(
                      builtin.un_b_data(
                        builtin.head_list(
                          builtin.tail_list(builtin.unconstr_fields(proof)),
                        ),
                      ),
                    ) == 17,
                  }
                }
              },
            }
          } else if tag == 9 {
            False
          } else {
            fail
          },
        }
      }
    }
  }

  else(_) {
    fail
  }
}

/// D14: exactly one withdrawal, of `Script(e)`, whose redeemer is
/// `DelegatedActionV1(own_hash, action)`. Its amount is not constrained.
fn delegated(
  tx: Transaction,
  own_hash: ByteArray,
  action: Data,
  exit_delegate_hash: ByteArray,
) -> Bool {
  let credential = builtin.constr_data(1, [builtin.b_data(exit_delegate_hash)])
  when tx.withdrawals is {
    [Pair(withdrawn, _)] -> {
      let withdrawn_data: Data = withdrawn
      and {
        builtin.equals_data(withdrawn_data, credential),
        builtin.equals_data(
          gateway_tx.lookup(tx.redeemers, builtin.constr_data(2, [credential])),
          builtin.constr_data(0, [builtin.b_data(own_hash), action]),
        ),
      }
    }
    _ -> False
  }
}

fn own_input(inputs: List<Input>, own_ref: OutputReference) -> Input {
  expect [input, ..rest] = inputs
  if input.output_reference == own_ref {
    input
  } else {
    own_input(rest, own_ref)
  }
}

/// The first input whose payment credential is this vault: the lead.
fn first_vault_input(inputs: List<Input>, own_hash: ByteArray) -> Input {
  expect [input, ..rest] = inputs
  if builtin.equals_bytearray(
    codec.payment_script_hash(input.output.address),
    own_hash,
  ) {
    input
  } else {
    first_vault_input(rest, own_hash)
  }
}

/// The fields of a lane `Constr _ [policy, name]` (the tag is not checked).
fn lane_fields(lane: Data) -> List<Data> {
  builtin.unconstr_fields(lane)
}

fn length(items: List<Data>) -> Int {
  when items is {
    [] -> 0
    [_, ..rest] -> 1 + length(rest)
  }
}

/// Field `index` of a constructor's field list.
fn field(fields: List<Data>, index: Int) -> Data {
  if index == 0 {
    builtin.head_list(fields)
  } else {
    field(builtin.tail_list(fields), index - 1)
  }
}

// ------------------------------------------------------------------
// Claims: `[claim_id, kind, quantity, vault_lovelace, recipient,
// reserved_height, reserved_at_ms]`, `recipient` raw Shelley address bytes.

fn user_withdrawals_only(claims: List<Data>) -> Bool {
  when claims is {
    [] -> True
    [claim, ..rest] ->
      builtin.un_i_data(field(builtin.unconstr_fields(claim), 1)) == 0 && user_withdrawals_only(
        rest,
      )
  }
}

fn claims_of(exits: List<Data>) -> List<Data> {
  when exits is {
    [] -> []
    [exit, ..rest] ->
      [builtin.head_list(builtin.unconstr_fields(exit)), ..claims_of(rest)]
  }
}

/// V5, positionally: output `i` pays `claim[i]`.
fn claims_paid(
  claims: List<Data>,
  outputs: List<transaction.Output>,
  shard_index: Int,
  policy: ByteArray,
  name: ByteArray,
  network_id: Int,
) -> Bool {
  when claims is {
    [] -> True
    [claim, ..rest] -> {
      let cf = builtin.unconstr_fields(claim)
      expect [output, ..others] = outputs
      and {
        claim_shape_valid(cf, shard_index),
        ov.pays_claim(
          output,
          builtin.un_b_data(field(cf, 4)),
          builtin.un_i_data(field(cf, 2)),
          builtin.un_i_data(field(cf, 3)),
          policy,
          name,
          network_id,
        ),
        claims_paid(rest, others, shard_index, policy, name, network_id),
      }
    }
  }
}

fn claim_shape_valid(cf: List<Data>, shard_index: Int) -> Bool {
  let recipient_length =
    builtin.length_of_bytearray(builtin.un_b_data(field(cf, 4)))
  let claim_id = builtin.un_b_data(builtin.head_list(cf))
  let quantity = builtin.un_i_data(field(cf, 2))
  let lovelace = builtin.un_i_data(field(cf, 3))
  and {
    builtin.length_of_bytearray(claim_id) == 32,
    builtin.index_bytearray(claim_id, 31) % 16 == shard_index,
    builtin.un_i_data(field(cf, 1)) >= 0,
    quantity >= 0,
    lovelace >= 0,
    quantity + lovelace > 0,
    recipient_length >= 1,
    recipient_length <= 128,
    builtin.un_i_data(field(cf, 5)) >= 0,
    builtin.un_i_data(field(cf, 6)) >= 0,
  }
}

fn sum_field(claims: List<Data>, index: Int) -> Int {
  when claims is {
    [] -> 0
    [claim, ..rest] ->
      builtin.un_i_data(field(builtin.unconstr_fields(claim), index)) + sum_field(
        rest,
        index,
      )
  }
}

fn joined_ids(claims: List<Data>) -> ByteArray {
  when claims is {
    [] -> #""
    [claim, ..rest] ->
      builtin.append_bytearray(
        builtin.un_b_data(builtin.head_list(builtin.unconstr_fields(claim))),
        joined_ids(rest),
      )
  }
}

fn ids_data(claims: List<Data>) -> List<Data> {
  when claims is {
    [] -> []
    [claim, ..rest] ->
      [
        builtin.b_data(
          builtin.un_b_data(builtin.head_list(builtin.unconstr_fields(claim))),
        ),
        ..ids_data(rest)
      ]
  }
}

/// Each claim's script-computed leaf, naming the lane id and the lane asset,
/// is proved at its script-computed key (V2). `status < 0` means exit mode.
fn claims_proved(
  exits: List<Data>,
  lane_id: ByteArray,
  policy: ByteArray,
  name: ByteArray,
  root: ByteArray,
  status: Int,
  exit_delay_ms: Int,
  lower_bound: Int,
  max_pause_ms: Int,
  claim_key_prefix: ByteArray,
) -> Bool {
  when exits is {
    [] -> True
    [exit, ..rest] -> {
      let ef = builtin.unconstr_fields(exit)
      let cf = builtin.unconstr_fields(builtin.head_list(ef))
      let kind = builtin.un_i_data(field(cf, 1))
      let matured = builtin.un_i_data(field(cf, 6)) + exit_delay_ms
      let timing =
        if status < 0 {
          kind == 0
        } else {
          and {
            kind == 0 || kind == 2,
            matured <= lower_bound,
            or {
              status == 0,
              kind == 0 && matured + max_pause_ms <= lower_bound,
            },
          }
        }
      let proof = builtin.head_list(builtin.tail_list(ef))
      let pf = builtin.unconstr_fields(proof)
      let claim_id = builtin.un_b_data(builtin.head_list(cf))
      and {
        timing,
        builtin.equals_bytearray(
          builtin.un_b_data(builtin.head_list(pf)),
          builtin.append_bytearray(claim_key_prefix, claim_id),
        ),
        builtin.equals_bytearray(
          builtin.un_b_data(builtin.head_list(builtin.tail_list(pf))),
          codec.claim_leaf(
            claim_id,
            lane_id,
            builtin.un_i_data(field(cf, 1)),
            codec.asset_value(policy, name, builtin.un_i_data(field(cf, 2))),
            builtin.un_i_data(field(cf, 3)),
            builtin.un_b_data(field(cf, 4)),
            builtin.un_i_data(field(cf, 5)),
            builtin.un_i_data(field(cf, 6)),
          ),
        ),
        state_proof.verify_inclusion(proof, root),
        claims_proved(
          rest,
          lane_id,
          policy,
          name,
          root,
          status,
          exit_delay_ms,
          lower_bound,
          max_pause_ms,
          claim_key_prefix,
        ),
      }
    }
  }
}

// ------------------------------------------------------------------
// SWEEP_UNATTRIBUTED

/// The entries of the `asset_value` array, `[policy, name, quantity]` each,
/// concatenated, when each has a 28-byte policy and a positive quantity equal
/// to the swept value's; a mismatched entry is prefixed with a stray `ff`.
fn swept_assets(assets: List<Data>, value: Data) -> ByteArray {
  when assets is {
    [] -> #""
    [asset, ..rest] -> {
      let af = builtin.unconstr_fields(asset)
      let policy = builtin.un_b_data(builtin.head_list(af))
      let name = builtin.un_b_data(field(af, 1))
      let quantity = builtin.un_i_data(field(af, 2))
      let entry =
        builtin.append_bytearray(
          builtin.append_bytearray(
            builtin.cons_bytearray(131, codec.bytes(policy)),
            codec.bytes(name),
          ),
          codec.uint(quantity),
        )
      let exact = and {
          quantity > 0,
          builtin.length_of_bytearray(policy) == 28,
          asset_of(value, policy, name) == quantity,
        }
      builtin.append_bytearray(
        if exact {
          entry
        } else {
          builtin.cons_bytearray(255, entry)
        },
        swept_assets(rest, value),
      )
    }
  }
}

/// The number of (policy, name) entries of a value map, the lovelace entry
/// included.
fn value_entries(policies: Pairs<Data, Data>) -> Int {
  when policies is {
    [] -> 0
    [Pair(_, tokens), ..rest] ->
      pairs_length(builtin.un_map_data(tokens)) + value_entries(rest)
  }
}

fn pairs_length(pairs: Pairs<Data, Data>) -> Int {
  when pairs is {
    [] -> 0
    [_, ..rest] -> 1 + pairs_length(rest)
  }
}

// ------------------------------------------------------------------
// Accept

/// Every vault input is deposit-shaped (`Constr 0`) and `laneOf(value)` is
/// the lane (V19).
fn deposits_shaped(
  domain_id: ByteArray,
  vaults: List<Input>,
  lane: ByteArray,
) -> Bool {
  when vaults is {
    [] -> True
    [input, ..rest] -> {
      let value: Data = input.output.value
      and {
        builtin.unconstr_index(inline_datum(input.output)) == 0,
        builtin.equals_bytearray(ov.lane_of(domain_id, value), lane),
        deposits_shaped(domain_id, rest, lane),
      }
    }
  }
}

/// Proof `i` shows `deposit/<DepositId of vault input i> = CREDITED` under
/// `root`.
fn deposits_proved(
  domain_id: ByteArray,
  proofs: List<Data>,
  vaults: List<Input>,
  lane: ByteArray,
  root: ByteArray,
  deposit_key_prefix: ByteArray,
) -> Bool {
  when vaults is {
    [] -> builtin.null_list(proofs)
    [input, ..rest] ->
      when proofs is {
        [] -> False
        [proof, ..more] -> and {
            ov.deposit_record_proved(
              proof,
              ov.deposit_id(
                lane,
                input.output_reference.transaction_id,
                input.output_reference.output_index,
              ),
              lane,
              root,
              0,
              deposit_key_prefix,
            ),
            deposits_proved(
              domain_id,
              more,
              rest,
              lane,
              root,
              deposit_key_prefix,
            ),
          }
      }
  }
}
