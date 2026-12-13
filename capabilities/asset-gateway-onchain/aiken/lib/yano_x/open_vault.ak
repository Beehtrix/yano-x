//// The ADR-065 open-vault identifiers and custody rules shared by the Aiken
//// open vault (`validators/open_vault.ak`) and its exit delegate
//// (`validators/open_vault_exit.ak`): the Aiken port of the julc
//// `OpenVaultCodec` and of the helpers `OpenVaultValidator` and
//// `OpenVaultExitDelegate` share
//// (`src/main/java/org/yanoproject/x/assets/onchain/`).
////
//// Every function reads its Data positionally with the same builtins as its
//// julc twin, so both backends reject the same inputs (I53).

use aiken/builtin
use cardano/transaction.{Input, Output, Transaction}
use yano_x/codec
use yano_x/gateway_tx.{asset_of, inline_datum, lovelace_of}
use yano_x/state_proof

// ------------------------------------------------------------------
// Identifiers (D2)

/// `laneId(asset) = VaultId(domain, asset, 1)`.
pub fn lane_id(
  domain_id: ByteArray,
  policy_id: ByteArray,
  asset_name: ByteArray,
) -> ByteArray {
  codec.vault_id(domain_id, policy_id, asset_name, 1)
}

/// `blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ [domain_id])`.
pub fn open_vault_id(domain_id: ByteArray) -> ByteArray {
  builtin.blake2b_256(
    builtin.append_bytearray(
      #"79616e6f2d61737365742d676174657761792d6f70656e2d7661756c742d763100",
      builtin.cons_bytearray(129, codec.bytes(domain_id)),
    ),
  )
}

/// `laneOf(value)`: `laneId` of the value's one native asset when it holds
/// exactly one, otherwise `OpenVaultId`.
pub fn lane_of(domain_id: ByteArray, value: Data) -> ByteArray {
  let rest = builtin.tail_list(builtin.un_map_data(value))
  if and {
    !builtin.null_list(rest),
    builtin.null_list(builtin.tail_list(rest)),
  } {
    let policy = builtin.head_list(rest)
    let tokens = builtin.un_map_data(builtin.snd_pair(policy))
    if builtin.null_list(builtin.tail_list(tokens)) {
      lane_id(
        domain_id,
        builtin.un_b_data(builtin.fst_pair(policy)),
        builtin.un_b_data(builtin.fst_pair(builtin.head_list(tokens))),
      )
    } else {
      open_vault_id(domain_id)
    }
  } else {
    open_vault_id(domain_id)
  }
}

/// `blake2b-256("yano-asset-gateway-deposit-v1\0" ‖ [vault_id, tx_id,
/// output_index])` (julc `GatewayCodec.depositId`).
pub fn deposit_id(
  vault_id: ByteArray,
  tx_id: ByteArray,
  output_index: Int,
) -> ByteArray {
  builtin.blake2b_256(
    builtin.append_bytearray(
      #"79616e6f2d61737365742d676174657761792d6465706f7369742d763100",
      builtin.append_bytearray(
        builtin.append_bytearray(
          builtin.cons_bytearray(131, codec.bytes(vault_id)),
          codec.bytes(tx_id),
        ),
        codec.uint(output_index),
      ),
    ),
  )
}

/// The `reason` field of a `DepositRecordV1`, read after `status`; callers
/// first check the record with `codec.deposit_status`.
pub fn deposit_reason(record: ByteArray) -> Int {
  let Pair(_, at_slot) = codec.read_uint(record, 104)
  let Pair(_, at_height) = codec.read_uint(record, at_slot)
  let Pair(_, at_shape) = codec.read_uint(record, at_height)
  let Pair(_, at_status) = codec.read_uint(record, at_shape)
  let Pair(_, at_reason) = codec.read_uint(record, at_status)
  let Pair(reason, _) = codec.read_uint(record, at_reason)
  reason
}

// ------------------------------------------------------------------
// Custody (D4)

/// Lane-clean for `lane`: lovelace alone, or lovelace and exactly one native
/// asset whose lane is `lane`. Two or more assets are never lane-clean.
pub fn lane_clean(domain_id: ByteArray, value: Data, lane: ByteArray) -> Bool {
  let rest = builtin.tail_list(builtin.un_map_data(value))
  builtin.null_list(rest) || and {
    builtin.null_list(builtin.tail_list(rest)),
    only_lane(domain_id, builtin.head_list(rest), lane),
  }
}

/// The one policy entry holds one token, whose lane is `lane` (never
/// `OpenVaultId`).
fn only_lane(
  domain_id: ByteArray,
  policy: Pair<Data, Data>,
  lane: ByteArray,
) -> Bool {
  let tokens = builtin.un_map_data(builtin.snd_pair(policy))
  and {
    builtin.null_list(builtin.tail_list(tokens)),
    builtin.equals_bytearray(
      lane_id(
        domain_id,
        builtin.un_b_data(builtin.fst_pair(policy)),
        builtin.un_b_data(builtin.fst_pair(builtin.head_list(tokens))),
      ),
      lane,
    ),
  }
}

/// V19: a lane is an `AssetId`, exactly `Constr 0 [policy, name]`, of a
/// native asset: a 28-byte policy and a name of at most 32 bytes.
pub fn lane_valid(lane: Data) -> Bool {
  let name = builtin.tail_list(builtin.unconstr_fields(lane))
  and {
    builtin.unconstr_index(lane) == 0,
    builtin.null_list(builtin.tail_list(name)),
    builtin.length_of_bytearray(
      builtin.un_b_data(builtin.head_list(builtin.unconstr_fields(lane))),
    ) == 28,
    builtin.length_of_bytearray(builtin.un_b_data(builtin.head_list(name))) <= 32,
  }
}

/// D3: the action has exactly its constructor's field count (`"34912118101"`
/// lists them for 0 to 10 as ASCII digits); a constructor above 10 fails.
pub fn arity_valid(action: Data, tag: Int) -> Bool {
  count(builtin.unconstr_fields(action)) == builtin.index_bytearray(
    "34912118101",
    tag,
  ) - 48
}

fn count(items: List<Data>) -> Int {
  when items is {
    [] -> 0
    [_, ..rest] -> 1 + count(rest)
  }
}

/// The lane id of accepted custody, or `#""` when the output is not accepted
/// custody: `LaneTopUpV1(L)` (`d87e 9f 5820 <L> ff`) holding lovelace alone,
/// or `LaneContinuationV1(L, ids)` (`d87d 9f 5820 <L> 80 ff`, or
/// `d87d 9f 5820 <L> 9f (5820 <id>){1..64} ff ff`) holding a lane-clean value,
/// read from the datum's canonical serialization.
pub fn custody_lane(domain_id: ByteArray, datum: Data, value: Data) -> ByteArray {
  let encoded = builtin.serialise_data(datum)
  let length = builtin.length_of_bytearray(encoded)
  let header =
    builtin.bytearray_to_integer(True, builtin.slice_bytearray(0, 5, encoded))
  let lane = builtin.slice_bytearray(5, 32, encoded)
  let top_up = and {
      header == 929837307936,
      length == 38,
      builtin.index_bytearray(encoded, 37) == 255,
      builtin.null_list(builtin.tail_list(builtin.un_map_data(value))),
    }
  let continuation = and {
      header == 929820530720,
      or {
        and {
          length == 39,
          builtin.bytearray_to_integer(
            True,
            builtin.slice_bytearray(37, 2, encoded),
          ) == 33023,
        },
        and {
          length >= 74,
          length <= 40 + 64 * 34,
          ( length - 40 ) % 34 == 0,
          builtin.index_bytearray(encoded, 37) == 159,
          builtin.bytearray_to_integer(
            True,
            builtin.slice_bytearray(length - 2, 2, encoded),
          ) == 65535,
          id_chunks(encoded, 38, length - 2),
        },
      },
      lane_clean(domain_id, value, lane),
    }
  if top_up || continuation {
    lane
  } else {
    #""
  }
}

/// `encoded[at, end)` is a run of 32-byte byte strings, `5820 <id>` each.
fn id_chunks(encoded: ByteArray, at: Int, end: Int) -> Bool {
  if at == end {
    True
  } else {
    and {
      builtin.index_bytearray(encoded, at) == 88,
      builtin.index_bytearray(encoded, at + 1) == 32,
      id_chunks(encoded, at + 34, end),
    }
  }
}

/// Every vault input is accepted custody of `lane` (V10 per lane).
pub fn vaults_accepted(
  domain_id: ByteArray,
  vaults: List<Input>,
  lane: ByteArray,
) -> Bool {
  when vaults is {
    [] -> True
    [input, ..rest] -> and {
        builtin.equals_bytearray(
          custody_lane(
            domain_id,
            inline_datum(input.output),
            input.output.value,
          ),
          lane,
        ),
        vaults_accepted(domain_id, rest, lane),
      }
  }
}

// ------------------------------------------------------------------
// Inputs

/// The inputs whose payment credential is the script `hash`, in ledger order.
pub fn vault_inputs(inputs: List<Input>, hash: ByteArray) -> List<Input> {
  when inputs is {
    [] -> []
    [input, ..rest] -> {
      let tail = vault_inputs(rest, hash)
      if builtin.equals_bytearray(
        codec.payment_script_hash(input.output.address),
        hash,
      ) {
        [input, ..tail]
      } else {
        tail
      }
    }
  }
}

/// Every vault input sits at the exact enterprise vault address.
pub fn exact_addresses(vaults: List<Input>, hash: ByteArray) -> Bool {
  when vaults is {
    [] -> True
    [input, ..rest] ->
      codec.is_enterprise_script(input.output.address, hash) && exact_addresses(
        rest,
        hash,
      )
  }
}

/// `shards + 256 * otherScripts` among the inputs: inputs carrying a shard
/// thread token, and script inputs that are neither the vault's nor a shard.
pub fn foreign_inputs(
  inputs: List<Input>,
  hash: ByteArray,
  shard_policy: ByteArray,
) -> Int {
  when inputs is {
    [] -> 0
    [input, ..rest] -> {
      let script_hash = codec.payment_script_hash(input.output.address)
      let count = foreign_inputs(rest, hash, shard_policy)
      if builtin.equals_bytearray(script_hash, hash) {
        count
      } else if gateway_tx.contains_policy(input.output.value, shard_policy) {
        count + 1
      } else if builtin.length_of_bytearray(script_hash) > 0 {
        count + 256
      } else {
        count
      }
    }
  }
}

pub fn input_lovelace(vaults: List<Input>) -> Int {
  when vaults is {
    [] -> 0
    [input, ..rest] -> lovelace_of(input.output.value) + input_lovelace(rest)
  }
}

pub fn input_asset(
  vaults: List<Input>,
  policy: ByteArray,
  name: ByteArray,
) -> Int {
  when vaults is {
    [] -> 0
    [input, ..rest] ->
      asset_of(input.output.value, policy, name) + input_asset(
        rest,
        policy,
        name,
      )
  }
}

// ------------------------------------------------------------------
// Outputs

pub fn outputs_length(outputs: List<Output>) -> Int {
  when outputs is {
    [] -> 0
    [_, ..rest] -> 1 + outputs_length(rest)
  }
}

/// Output `index`; fails past the end, as the julc `JulcList.get` does.
pub fn output_at(outputs: List<Output>, index: Int) -> Output {
  expect [output, ..rest] = outputs
  if index == 0 {
    output
  } else {
    output_at(rest, index - 1)
  }
}

/// The payment-key hash of an address whose payment credential is a key;
/// empty otherwise.
pub fn payment_key_hash(address: Data) -> ByteArray {
  let payment = builtin.head_list(builtin.unconstr_fields(address))
  if builtin.unconstr_index(payment) == 0 {
    builtin.un_b_data(builtin.head_list(builtin.unconstr_fields(payment)))
  } else {
    #""
  }
}

/// V5: the output pays a key-payment `recipient` (raw address bytes) exactly
/// `quantity` of the lane asset plus at least `vault_lovelace`.
pub fn pays_claim(
  output: Output,
  recipient: ByteArray,
  quantity: Int,
  vault_lovelace: Int,
  policy: ByteArray,
  name: ByteArray,
  network_id: Int,
) -> Bool {
  let address: Data = output.address
  and {
    asset_of(output.value, policy, name) == quantity,
    lovelace_of(output.value) >= vault_lovelace,
    builtin.length_of_bytearray(payment_key_hash(address)) == 28,
    builtin.equals_bytearray(
      codec.address_bytes(address, network_id),
      recipient,
    ),
  }
}

/// V6/V7/V19/V23/V25: output `index` is the only output with the vault's
/// payment credential, at the exact enterprise address, lane-clean, with no
/// reference script and the inline datum `LaneContinuationV1(laneId, ids)`.
/// A payout debits exactly `quantity` and `lovelace` and keeps at least
/// `floor` lovelace; a merge keeps the lane asset exactly and at least the
/// inputs' lovelace.
pub fn continuation_valid(
  domain_id: ByteArray,
  outputs: List<Output>,
  index: Int,
  hash: ByteArray,
  vaults: List<Input>,
  policy: ByteArray,
  name: ByteArray,
  quantity: Int,
  lovelace: Int,
  ids: List<Data>,
  merge: Bool,
  floor: Int,
) -> Bool {
  let out = output_at(outputs, index)
  let value: Data = out.value
  let lane = lane_id(domain_id, policy, name)
  let out_lovelace = lovelace_of(out.value)
  let in_lovelace = input_lovelace(vaults)
  let out_asset = asset_of(out.value, policy, name)
  let in_asset = input_asset(vaults, policy, name)
  let amounts =
    if merge {
      out_lovelace >= in_lovelace && out_asset == in_asset
    } else {
      and {
        out_lovelace == in_lovelace - lovelace,
        out_asset == in_asset - quantity,
        out_lovelace >= floor,
      }
    }
  and {
    amounts,
    lane_clean(domain_id, value, lane),
    // Matched as julc reads `Optional.isEmpty()`, by constructor.
    when out.reference_script is {
      None -> True
      _ -> False
    },
    codec.is_enterprise_script(out.address, hash),
    gateway_tx.outputs_with_credential(outputs, hash) == 1,
    builtin.equals_data(
      inline_datum(out),
      builtin.constr_data(4, [builtin.b_data(lane), builtin.list_data(ids)]),
    ),
  }
}

/// The first output with the vault's payment credential, or -1.
pub fn vault_output_index(
  outputs: List<Output>,
  hash: ByteArray,
  index: Int,
) -> Int {
  when outputs is {
    [] -> -1
    [output, ..rest] ->
      if builtin.equals_bytearray(
        codec.payment_script_hash(output.address),
        hash,
      ) {
        index
      } else {
        vault_output_index(rest, hash, index + 1)
      }
  }
}

/// The vault inputs merge into one continuation wherever it sits; no shard
/// and no other script input; no floor (V23, V25).
pub fn merge_valid(
  domain_id: ByteArray,
  tx: Transaction,
  hash: ByteArray,
  vaults: List<Input>,
  policy: ByteArray,
  name: ByteArray,
  shard_policy: ByteArray,
) -> Bool {
  let index = vault_output_index(tx.outputs, hash, 0)
  and {
    foreign_inputs(tx.inputs, hash, shard_policy) == 0,
    index >= 0,
    continuation_valid(
      domain_id,
      tx.outputs,
      index,
      hash,
      vaults,
      policy,
      name,
      0,
      0,
      [],
      True,
      0,
    ),
  }
}

/// The ids that inputs carrying the thread token named
/// `[shard_index] ‖ vault_hash` insert, concatenated in redeemer order.
pub fn shard_inserts(
  tx: Transaction,
  shard_policy: ByteArray,
  shard_index: Int,
  vault_hash: ByteArray,
) -> ByteArray {
  shard_inserts_in(
    tx,
    tx.inputs,
    shard_policy,
    builtin.cons_bytearray(shard_index, vault_hash),
  )
}

fn shard_inserts_in(
  tx: Transaction,
  inputs: List<Input>,
  shard_policy: ByteArray,
  name: ByteArray,
) -> ByteArray {
  when inputs is {
    [] -> #""
    [input, ..rest] -> {
      let tail = shard_inserts_in(tx, rest, shard_policy, name)
      if asset_of(input.output.value, shard_policy, name) == 1 {
        builtin.append_bytearray(
          insert_ids(
            builtin.un_list_data(
              builtin.head_list(
                builtin.unconstr_fields(
                  gateway_tx.spend_redeemer(
                    tx.redeemers,
                    input.output_reference,
                  ),
                ),
              ),
            ),
          ),
          tail,
        )
      } else {
        tail
      }
    }
  }
}

fn insert_ids(inserts: List<Data>) -> ByteArray {
  when inserts is {
    [] -> #""
    [insert, ..rest] ->
      builtin.append_bytearray(
        builtin.un_b_data(builtin.head_list(builtin.unconstr_fields(insert))),
        insert_ids(rest),
      )
  }
}

// ------------------------------------------------------------------
// Refunds (V22, V25)

/// `paid` holds exactly the native assets of `spent` and at least its
/// lovelace.
pub fn native_assets_kept(paid: Data, spent: Data) -> Bool {
  and {
    lovelace_of(paid) >= lovelace_of(spent),
    builtin.equals_data(
      builtin.map_data(builtin.tail_list(builtin.un_map_data(paid))),
      builtin.map_data(builtin.tail_list(builtin.un_map_data(spent))),
    ),
  }
}

/// A refund: the one vault input is deposit-shaped, its `refundKeyHash`
/// signs, and output 0 pays its `refundAddress` exactly its native assets and
/// at least its lovelace; no other script input and no output with the
/// vault's credential.
pub fn refund_shape_valid(
  tx: Transaction,
  hash: ByteArray,
  vaults: List<Input>,
  shard_policy: ByteArray,
  network_id: Int,
) -> Bool {
  expect [deposit, ..others] = vaults
  let datum = inline_datum(deposit.output)
  let fields = builtin.unconstr_fields(datum)
  let f1 = builtin.tail_list(fields)
  let refund_address = builtin.un_b_data(builtin.head_list(f1))
  let f2 = builtin.tail_list(f1)
  let refund_key_hash = builtin.un_b_data(builtin.head_list(f2))
  expect [refund, ..] = tx.outputs
  and {
    builtin.null_list(others),
    builtin.unconstr_index(datum) == 0,
    foreign_inputs(tx.inputs, hash, shard_policy) == 0,
    builtin.null_list(builtin.tail_list(f2)),
    builtin.length_of_bytearray(refund_key_hash) == 28,
    gateway_tx.signed_by(tx.extra_signatories, refund_key_hash),
    native_assets_kept(refund.value, deposit.output.value),
    builtin.equals_bytearray(
      codec.address_bytes(refund.address, network_id),
      refund_address,
    ),
    gateway_tx.outputs_with_credential(tx.outputs, hash) == 0,
  }
}

/// The proof shows `deposit/<deposit_id>` with `status` under `root`, the
/// record naming `vault_id`.
pub fn deposit_record_proved(
  proof: Data,
  deposit_id: ByteArray,
  vault_id: ByteArray,
  root: ByteArray,
  status: Int,
  deposit_key_prefix: ByteArray,
) -> Bool {
  let pf = builtin.unconstr_fields(proof)
  and {
    builtin.equals_bytearray(
      builtin.un_b_data(builtin.head_list(pf)),
      builtin.append_bytearray(deposit_key_prefix, deposit_id),
    ),
    codec.deposit_status(
      builtin.un_b_data(builtin.head_list(builtin.tail_list(pf))),
      deposit_id,
      vault_id,
    ) == status,
    state_proof.verify_inclusion(proof, root),
  }
}

/// `DepositId(laneOf(value), outpoint)` of a spent input (V20).
pub fn deposit_id_of(domain_id: ByteArray, input: Input) -> ByteArray {
  deposit_id(
    lane_of(domain_id, input.output.value),
    input.output_reference.transaction_id,
    input.output_reference.output_index,
  )
}
