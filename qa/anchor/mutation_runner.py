"""Shared runner for mutation scripts (copied from qa/adr071 on the ADR-071 branches).

Each script lists mutations as (invariant, name, path, old, new, tests): one exact source edit and the Gradle test
selection that must fail when it is applied. The runner:

1. runs every distinct test selection on the unmutated tree first; any failure there stops the run (exit 2), since a
   kill would mean nothing;
2. applies each edit (it must match exactly once), runs its tests and restores the file;
3. counts a mutation as KILLED only when Gradle failed with a failing-test marker in its output. A passing run is
   SURVIVED; any other Gradle failure (compilation, configuration, a crashed worker) is a RUNNER-ERROR;
4. exits 1 if any mutation is not KILLED, except a SURVIVED mutation the script lists in expected_survivors.

Scripts pass Gradle flags through: python3 -I qa/anchor/<script>.py -PyanoVersion=... [other Gradle flags]
"""
import pathlib
import re
import subprocess
import sys

FAILING_TEST = re.compile(r"There were failing tests|\d+ tests? completed, \d+ failed|^\S.* > .*\bFAILED$",
                          re.MULTILINE)


def _gradle(tests, flags):
    command = ["./gradlew", *tests.split(), *flags, "--offline", "-q"]
    run = subprocess.run(command, capture_output=True, text=True)
    return run.returncode, run.stdout + run.stderr


def _tail(output, lines=25):
    return "\n".join(output.strip().splitlines()[-lines:])


def run(mutations, expected_survivors=()):
    flags = sys.argv[1:]
    expected = set(expected_survivors)
    unknown = expected - {m[1] for m in mutations}
    if unknown:
        raise SystemExit(f"expected survivors that are not mutations: {sorted(unknown)}")

    selections = list(dict.fromkeys(m[5] for m in mutations))
    for tests in selections:
        code, output = _gradle(tests, flags)
        if code != 0:
            print(f"BASELINE FAILED  [{tests}]\n{_tail(output)}", flush=True)
            sys.exit(2)
    print(f"baseline: {len(selections)} test selections pass on the unmutated tree\n", flush=True)

    results = []
    for invariant, name, path, old, new, tests in mutations:
        file = pathlib.Path(path)
        source = file.read_text()
        if source.count(old) != 1:
            raise SystemExit(f"{invariant} {name}: the rule matches {source.count(old)} times in {path}")
        file.write_text(source.replace(old, new))
        try:
            code, output = _gradle(tests, flags)
        finally:
            file.write_text(source)
        if code == 0:
            verdict = "SURVIVED"
        elif FAILING_TEST.search(output):
            verdict = "KILLED"
        else:
            verdict = "RUNNER-ERROR"
        results.append((invariant, name, verdict))
        print(f"{invariant:4} {verdict:13} {name}  [{tests}]", flush=True)
        if verdict == "RUNNER-ERROR":
            print("     " + _tail(output, 10).replace("\n", "\n     "), flush=True)

    killed = sum(1 for r in results if r[2] == "KILLED")
    allowed = [r for r in results if r[2] == "SURVIVED" and r[1] in expected]
    unexpected = [r for r in results if r[2] != "KILLED" and r not in allowed]
    print(f"\n{killed} of {len(results)} mutations killed by their tests; "
          f"{len(allowed)} expected survivors; {len(unexpected)} unexpected")
    sys.exit(1 if unexpected else 0)
