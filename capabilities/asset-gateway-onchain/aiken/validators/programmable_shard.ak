//// ADR-061 D5 shard binding variant, Aiken backend: the ADR-059 D8c nullifier
//// shard for a CIP-113 vault.
////
//// The same validator as the julc `ProgrammableShardValidator`
//// (`src/main/java/org/yanoproject/x/assets/onchain/ProgrammableShardValidator.java`),
//// rule for rule; `AssetShardBackendDifferentialTest` runs both on the same
//// transactions. It is `asset_shard` with one predicate replaced: a CIP-113
//// vault transaction spends every vault input with PLB, so instead of an
//// input whose payment credential is the vault script, the shard requires
//// `Script(vault_script_hash)` among the withdrawals, which means the custody
//// script `h` ran. The datum, redeemer, fold, proof-shape rules and
//// continuation rules are `asset_shard`'s, shared through `yano_x/shard`.
////
//// Parameters: `seed_tx_id`, `seed_index`. As `asset_shard`, the script is its
//// own thread policy (carrier-token provenance): the token of shard `i` is
//// `[i] ‖ h`, minted here with the empty root, and the shard requires
//// `Script(h)` among the withdrawals for the `h` its token names.

use aiken/builtin
use cardano/address.{Credential, Script}
use cardano/assets.{PolicyId}
use cardano/transaction.{InlineDatum, Input, OutputReference, Transaction}
use yano_x/shard.{
  contains_policy, continuation, fold, held_name, is_enterprise_script,
  lovelace_of, mint_valid, outputs_with_credential, own_input,
  payment_script_hash, thread_only, vault_of,
}

validator programmable_shard(seed_tx_id: ByteArray, seed_index: Int) {
  mint(_redeemer: Data, policy_id: PolicyId, self: Transaction) {
    mint_valid(self, policy_id, seed_tx_id, seed_index)
  }

  spend(
    _datum: Option<Data>,
    redeemer: Data,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    expect Some(own) = own_input(self.inputs, own_ref, None)
    let own_hash = payment_script_hash(own.output.address)
    expect InlineDatum(datum) = own.output.datum
    let fields = builtin.unconstr_fields(datum)
    let version = builtin.un_i_data(builtin.head_list(fields))
    let f1 = builtin.tail_list(fields)
    let shard_index = builtin.un_i_data(builtin.head_list(f1))
    let f2 = builtin.tail_list(f1)
    let root = builtin.un_b_data(builtin.head_list(f2))
    let inserts =
      builtin.un_list_data(builtin.head_list(builtin.unconstr_fields(redeemer)))
    let name = held_name(own.output.value, own_hash, shard_index)
    and {
      builtin.unconstr_index(datum) == 0,
      version == 1,
      builtin.null_list(builtin.tail_list(f2)),
      shard_index >= 0,
      shard_index < 16,
      builtin.length_of_bytearray(root) == 32,
      !builtin.null_list(inserts),
      builtin.length_of_bytearray(name) == 29,
      withdrawn(self.withdrawals, vault_of(name)),
      !contains_policy(self.mint, own_hash),
      outputs_with_credential(self.outputs, own_hash) == 1,
      {
        let final_root = fold(inserts, root, shard_index)
        let next = continuation(self.outputs, own_hash)
        let expected: Data =
          builtin.constr_data(
            0,
            [
              builtin.i_data(1),
              builtin.i_data(shard_index),
              builtin.b_data(final_root),
            ],
          )
        and {
          builtin.length_of_bytearray(final_root) == 32,
          is_enterprise_script(next.address, own_hash),
          thread_only(next.value, own_hash, name),
          lovelace_of(next.value) >= lovelace_of(own.output.value),
          when next.reference_script is {
            None -> True
            _ -> False
          },
          when next.datum is {
            InlineDatum(d) -> builtin.equals_data(d, expected)
            _ -> False
          },
        }
      },
    }
  }

  else(_) {
    fail
  }
}

/// True when `Script(vault_script_hash)` is among the withdrawals, at any
/// amount.
fn withdrawn(
  withdrawals: Pairs<Credential, Int>,
  vault_script_hash: ByteArray,
) -> Bool {
  when withdrawals is {
    [] -> False
    [Pair(credential, _), ..rest] ->
      when credential is {
        Script(hash) -> builtin.equals_bytearray(hash, vault_script_hash)
        _ -> False
      } || withdrawn(rest, vault_script_hash)
  }
}
