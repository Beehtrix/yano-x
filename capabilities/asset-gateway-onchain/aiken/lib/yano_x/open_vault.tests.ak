//// Tests of `yano_x/open_vault`: the ADR-065 D2 identifiers against golden
//// vectors computed outside the code under test (Python `hashlib.blake2b`
//// over hand-encoded canonical CBOR, the same vectors as the Java
//// `OpenVaultIdentifierTest`), `lane_of`, and the D4 custody predicate.

use aiken/builtin
use yano_x/open_vault as ov

fn domain() -> ByteArray {
  #"d94251a85e277f2a29264089e933105f491f07a1280a6cc428e3f68878d424e1"
}

fn usdm_policy() -> ByteArray {
  #"7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a"
}

fn eurm_policy() -> ByteArray {
  #"7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b"
}

fn usdm_lane() -> ByteArray {
  #"46370e56ccbbbd7f6bd12827e8b5a0c0c1fcb537515cae5777d442b0b755f888"
}

fn open_id() -> ByteArray {
  #"c72f2f2255823ba43e01a977729bf7bbc62362ab08f8a37c37b787fca5288b2d"
}

/// A ledger value: lovelace first, then each `(policy, name, quantity)`.
fn value(lovelace: Int, assets: List<(ByteArray, ByteArray, Int)>) -> Data {
  builtin.map_data(
    [
      Pair(
        builtin.b_data(#""),
        builtin.map_data([Pair(builtin.b_data(#""), builtin.i_data(lovelace))]),
      ),
      ..policies(assets)
    ],
  )
}

fn policies(assets: List<(ByteArray, ByteArray, Int)>) -> Pairs<Data, Data> {
  when assets is {
    [] -> []
    [(policy, name, quantity), ..rest] ->
      [
        Pair(
          builtin.b_data(policy),
          builtin.map_data(
            [Pair(builtin.b_data(name), builtin.i_data(quantity))],
          ),
        ),
        ..policies(rest)
      ]
  }
}

test lane_id_is_the_golden_vector() {
  and {
    ov.lane_id(domain(), usdm_policy(), "USDM") == usdm_lane(),
    ov.lane_id(domain(), eurm_policy(), "EURM") == #"c6a36e1296fc9c2c7a73d38bf34c4b81eacc13965bf1dbcfbb05291bb56a69fe",
  }
}

test open_vault_id_is_the_golden_vector() {
  ov.open_vault_id(domain()) == open_id()
}

test lane_of_one_asset_is_its_lane() {
  ov.lane_of(domain(), value(2000000, [(usdm_policy(), "USDM", 5)])) == usdm_lane()
}

test lane_of_lovelace_or_two_assets_is_the_open_vault() {
  and {
    ov.lane_of(domain(), value(2000000, [])) == open_id(),
    ov.lane_of(
      domain(),
      value(2000000, [(usdm_policy(), "USDM", 5), (eurm_policy(), "EURM", 1)]),
    ) == open_id(),
  }
}

test custody_is_judged_on_datum_and_value() {
  let continuation =
    builtin.constr_data(4, [builtin.b_data(usdm_lane()), builtin.list_data([])])
  let paid =
    builtin.constr_data(
      4,
      [
        builtin.b_data(usdm_lane()),
        builtin.list_data([builtin.b_data(open_id())]),
      ],
    )
  let top_up = builtin.constr_data(5, [builtin.b_data(usdm_lane())])
  let clean = value(2000000, [(usdm_policy(), "USDM", 5)])
  let foreign = value(2000000, [(eurm_policy(), "EURM", 5)])
  let lovelace = value(2000000, [])
  and {
    ov.custody_lane(domain(), continuation, clean) == usdm_lane(),
    ov.custody_lane(domain(), paid, clean) == usdm_lane(),
    ov.custody_lane(domain(), continuation, lovelace) == usdm_lane(),
    ov.custody_lane(domain(), top_up, lovelace) == usdm_lane(),
    ov.custody_lane(domain(), continuation, foreign) == #"",
    ov.custody_lane(domain(), top_up, clean) == #"",
    ov.custody_lane(
      domain(),
      builtin.constr_data(1, [builtin.list_data([])]),
      clean,
    ) == #"",
    ov.custody_lane(domain(), builtin.constr_data(2, []), lovelace) == #"",
    ov.custody_lane(domain(), builtin.i_data(7), clean) == #"",
  }
}
