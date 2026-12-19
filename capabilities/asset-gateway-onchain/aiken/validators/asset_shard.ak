//// ADR-059 D8c nullifier shard, Aiken backend (r23).
////
//// The same validator as the julc `AssetShardValidator`
//// (`src/main/java/org/yanoproject/x/assets/onchain/AssetShardValidator.java`),
//// rule for rule; `AssetShardBackendDifferentialTest` runs both on the same
//// transactions. A deployment selects one backend with `shard-backend`.
////
//// Parameters, in the D4 order: `seed_tx_id`, `seed_index`. The script is its
//// own thread policy (carrier-token provenance): the token of shard `i` of the
//// vault `V` is `[i] ‖ V`, minted only by this script's `mint` handler
//// (`shard.mint_valid`: the seed is spent; exactly 16 tokens of one `V`; each
//// at this script's own enterprise address with the empty root), and the vault
//// pins this script's hash and looks up `[i] ‖ own hash`.
//// Datum `ShardDatumV1 = Constr 0 [1, shard_index, nullifier_root]`. Redeemer
//// `InsertBatch = Constr 0 [[Insert = Constr 0 [id, proof]]]`, the proof in
//// the aiken-lang/merkle-patricia-forestry v2.1.0 format.
////
//// A spend requires: the own input holds the thread token
//// `[shard_index] ‖ V`; an input at the vault `V` is spent in the same
//// transaction; every id is 32 bytes, routes to
//// this shard by its last nibble and is absent under the running root, which
//// then advances to the post-insert root (`mpf_guard.insert`); exactly one
//// output has this script's payment credential, at the exact enterprise
//// address, with no reference script, holding only lovelace (at least the
//// spent shard's) and the one thread token, with
//// `ShardDatumV1(1, shard_index, final_root)`; and the mint never touches the
//// thread policy. The MPF value of an id is the id itself.
////
//// The redeemer, values and addresses are read from their Plutus Data
//// positionally, as the julc script reads them: a constructor tag is checked
//// only where the julc script checks it (the datum and the proof step kind),
//// and extra fields are ignored, so both backends accept the same encodings.

use aiken/builtin
use cardano/assets.{PolicyId}
use cardano/transaction.{InlineDatum, Input, OutputReference, Transaction}
use yano_x/shard.{
  contains_policy, continuation, fold, held_name, is_enterprise_script,
  lovelace_of, mint_valid, outputs_with_credential, own_input,
  payment_script_hash, thread_only, vault_of,
}

validator asset_shard(seed_tx_id: ByteArray, seed_index: Int) {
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
      vault_spent(self.inputs, vault_of(name)),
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

fn vault_spent(inputs: List<Input>, vault_script_hash: ByteArray) -> Bool {
  when inputs is {
    [] -> False
    [input, ..rest] ->
      builtin.equals_bytearray(
        payment_script_hash(input.output.address),
        vault_script_hash,
      ) || vault_spent(rest, vault_script_hash)
  }
}
