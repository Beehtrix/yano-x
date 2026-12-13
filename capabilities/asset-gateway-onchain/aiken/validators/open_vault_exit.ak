//// ADR-065 D14 exit delegate `e` of the open vault, Aiken backend: the
//// EXIT-only actions `RefundAbsent` (5), `RefundUncredited` (6),
//// `BalanceExit` (7) and `Consolidate` (8).
////
//// The same validator as the julc `OpenVaultExitDelegate`
//// (`src/main/java/org/yanoproject/x/assets/onchain/OpenVaultExitDelegate.java`),
//// rule for rule; `OpenVaultBackendDifferentialTest` runs both on the same
//// script contexts (I53).
////
//// It is derived first, from the open vault's parameters; the open vault
//// takes this script's hash as its last parameter. Native delegation rule
//// (D14, V24): the redeemer is `DelegatedActionV1(openVaultScriptHash,
//// action) = Constr 0 [hash, action]`. This script finds the inputs whose
//// payment credential is that hash, requires the lead one's spend redeemer
//// to equal the action, checks V11 (the exit-mode thread is `EXIT`) itself
//// and runs the action's full rules over those inputs at the exact
//// enterprise address. The withdrawal's amount is not constrained.
////
//// Handlers: `withdraw` runs the actions; `publish` accepts only
//// `RegisterCredential`; `spend` and every other purpose fail. Data is read
//// positionally, as the julc script reads it.

use aiken/builtin
use cardano/address.{Credential, Script}
use cardano/certificate.{Certificate, RegisterCredential}
use cardano/transaction.{Input, Transaction}
use yano_x/codec
use yano_x/gateway_tx.{asset_of, lovelace_of}
use yano_x/open_vault as ov
use yano_x/state_proof

validator open_vault_exit(
  gateway_domain_id: ByteArray,
  address_network_id: Int,
  _anchor_thread_policy_id: ByteArray,
  _anchor_thread_asset_name: ByteArray,
  _anchor_script_hash: ByteArray,
  _chain_genesis_id: ByteArray,
  _application_id: ByteArray,
  _commitment_profile_id: ByteArray,
  _format_fingerprint: ByteArray,
  shard_thread_policy_id: ByteArray,
  exit_mode_thread_policy_id: ByteArray,
  exit_mode_script_hash: ByteArray,
  _claim_key_prefix: ByteArray,
  deposit_key_prefix: ByteArray,
  exit_key_prefix: ByteArray,
  _domain_status_key: ByteArray,
  _max_settle_batch: Int,
  _max_exit_batch: Int,
  continuation_floor: Int,
  _exit_delay_floor_ms: Int,
  _exit_delay_ceiling_ms: Int,
  _max_pause_ms: Int,
) {
  withdraw(redeemer: Data, account: Credential, self: Transaction) {
    when account is {
      Script(own_hash) -> {
        let delegated = builtin.unconstr_fields(redeemer)
        let vault_hash = builtin.un_b_data(builtin.head_list(delegated))
        let action = builtin.head_list(builtin.tail_list(delegated))
        let vaults = ov.vault_inputs(self.inputs, vault_hash)
        let mode =
          gateway_tx.exit_mode_datum(
            self.reference_inputs,
            exit_mode_thread_policy_id,
            exit_mode_script_hash,
          )
        let tag = builtin.unconstr_index(action)
        let mint: Data = self.mint
        let own_credential = builtin.constr_data(1, [builtin.b_data(own_hash)])
        when vaults is {
          [] -> False
          [lead, ..others] ->
            if or {
              builtin.unconstr_index(mode) != 1,
              tag < 5,
              tag > 8,
              // DelegatedActionV1 is exactly Constr 0 [hash, action]; the
              // action has exactly its D3 field count.
              builtin.unconstr_index(redeemer) != 0,
              !builtin.null_list(
                builtin.tail_list(builtin.tail_list(delegated)),
              ),
              !ov.arity_valid(action, tag),
              builtin.length_of_bytearray(vault_hash) != 28,
              !builtin.equals_data(
                gateway_tx.spend_redeemer(self.redeemers, lead.output_reference),
                action,
              ),
              !ov.exact_addresses(vaults, vault_hash),
              self.certificates != [],
              !only_withdrawal(self, own_credential),
              gateway_tx.contains_policy(mint, shard_thread_policy_id),
            } {
              False
            } else {
              let fields = builtin.unconstr_fields(action)
              let frozen_root = gateway_tx.frozen_root(mode)
              if tag == 5 {
                // RefundAbsent: absence of `deposit/<DepositId>` under
                // `frozenRoot`, the id from the value (V20).
                let proof = builtin.head_list(fields)
                and {
                  ov.refund_shape_valid(
                    self,
                    vault_hash,
                    vaults,
                    shard_thread_policy_id,
                    address_network_id,
                  ),
                  builtin.equals_bytearray(
                    builtin.un_b_data(
                      builtin.head_list(builtin.unconstr_fields(proof)),
                    ),
                    builtin.append_bytearray(
                      deposit_key_prefix,
                      ov.deposit_id_of(gateway_domain_id, lead),
                    ),
                  ),
                  state_proof.verify_absence(proof, frozen_root),
                }
              } else if tag == 6 {
                // RefundUncredited: the record is UNCREDITED under
                // `frozenRoot`, the id from the value (V20).
                let value: Data = lead.output.value
                and {
                  ov.refund_shape_valid(
                    self,
                    vault_hash,
                    vaults,
                    shard_thread_policy_id,
                    address_network_id,
                  ),
                  ov.deposit_record_proved(
                    builtin.head_list(fields),
                    ov.deposit_id_of(gateway_domain_id, lead),
                    ov.lane_of(gateway_domain_id, value),
                    frozen_root,
                    1,
                    deposit_key_prefix,
                  ),
                }
              } else if tag == 7 {
                // BalanceExit (059-D8g §4, D16).
                let lane = builtin.unconstr_fields(field(fields, 7))
                let policy = builtin.un_b_data(builtin.head_list(lane))
                ov.lane_valid(field(fields, 7)) && balance_exit_valid(
                  fields,
                  policy,
                  builtin.un_b_data(field(lane, 1)),
                  frozen_root,
                  self,
                  vault_hash,
                  vaults,
                  gateway_domain_id,
                  address_network_id,
                  shard_thread_policy_id,
                  exit_key_prefix,
                  continuation_floor,
                )
              } else {
                // Consolidate: two or more accepted inputs of the lane merge.
                let lane = builtin.unconstr_fields(builtin.head_list(fields))
                let policy = builtin.un_b_data(builtin.head_list(lane))
                and {
                  ov.lane_valid(builtin.head_list(fields)),
                  {
                    let name = builtin.un_b_data(field(lane, 1))
                    and {
                      others != [],
                      ov.vaults_accepted(
                        gateway_domain_id,
                        vaults,
                        ov.lane_id(gateway_domain_id, policy, name),
                      ),
                      ov.merge_valid(
                        gateway_domain_id,
                        self,
                        vault_hash,
                        vaults,
                        policy,
                        name,
                        shard_thread_policy_id,
                      ),
                    }
                  },
                }
              }
            }
        }
      }
      _ -> False
    }
  }

  publish(_redeemer: Data, certificate: Certificate, _self: Transaction) {
    // Registering this credential is the only certificate it witnesses (D14).
    when certificate is {
      RegisterCredential { .. } -> True
      _ -> False
    }
  }

  else(_) {
    fail
  }
}

/// Exactly one withdrawal, of this script's own credential.
fn only_withdrawal(tx: Transaction, own_credential: Data) -> Bool {
  when tx.withdrawals is {
    [Pair(withdrawn, _)] -> {
      let withdrawn_data: Data = withdrawn
      builtin.equals_data(withdrawn_data, own_credential)
    }
    _ -> False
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

/// `BalanceExit(holder_id, holder_key_hash, amount, vault_lovelace,
/// recipient, proof, shard_index, lane)`: one exit leaf under `frozenRoot`,
/// one singleton escape-id insert, the payout at output 0 and the
/// continuation at output 1.
fn balance_exit_valid(
  fields: List<Data>,
  policy: ByteArray,
  name: ByteArray,
  frozen_root: ByteArray,
  tx: Transaction,
  vault_hash: ByteArray,
  vaults: List<Input>,
  domain_id: ByteArray,
  network_id: Int,
  shard_policy: ByteArray,
  exit_key_prefix: ByteArray,
  continuation_floor: Int,
) -> Bool {
  let lane_id = ov.lane_id(domain_id, policy, name)
  let holder_id = builtin.un_b_data(builtin.head_list(fields))
  let holder_length = builtin.length_of_bytearray(holder_id)
  let escape_id = codec.escape_id(lane_id, holder_id)
  let proof = field(fields, 5)
  let pf = builtin.unconstr_fields(proof)
  let amount = builtin.un_i_data(field(fields, 2))
  let lovelace = builtin.un_i_data(field(fields, 3))
  let holder_key_hash = builtin.un_b_data(field(fields, 1))
  let shard_index = builtin.un_i_data(field(fields, 6))
  expect [payout, ..] = tx.outputs
  let address: Data = payout.address
  and {
    holder_length >= 1,
    holder_length <= 64,
    builtin.length_of_bytearray(holder_key_hash) == 28,
    amount >= 0,
    lovelace >= 0,
    amount + lovelace > 0,
    gateway_tx.signed_by(tx.extra_signatories, holder_key_hash),
    builtin.equals_bytearray(
      builtin.un_b_data(builtin.head_list(pf)),
      builtin.append_bytearray(
        builtin.append_bytearray(exit_key_prefix, lane_id),
        holder_id,
      ),
    ),
    builtin.equals_bytearray(
      builtin.un_b_data(builtin.head_list(builtin.tail_list(pf))),
      codec.exit_leaf(holder_key_hash, lane_id, amount, lovelace),
    ),
    state_proof.verify_inclusion(proof, frozen_root),
    builtin.index_bytearray(escape_id, 31) % 16 == shard_index,
    builtin.equals_bytearray(
      ov.shard_inserts(tx, shard_policy, shard_index, vault_hash),
      escape_id,
    ),
    ov.vaults_accepted(domain_id, vaults, lane_id),
    ov.foreign_inputs(tx.inputs, vault_hash, shard_policy) == 1,
    ov.outputs_length(tx.outputs) > 1,
    asset_of(payout.value, policy, name) == amount,
    lovelace_of(payout.value) >= lovelace,
    builtin.length_of_bytearray(ov.payment_key_hash(address)) == 28,
    builtin.equals_bytearray(
      codec.address_bytes(address, network_id),
      builtin.un_b_data(field(fields, 4)),
    ),
    ov.continuation_valid(
      domain_id,
      tx.outputs,
      1,
      vault_hash,
      vaults,
      policy,
      name,
      amount,
      lovelace,
      [builtin.b_data(escape_id)],
      False,
      continuation_floor,
    ),
  }
}
