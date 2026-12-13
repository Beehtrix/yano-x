"""Render results.json as qa/adr073/mutations.md."""
import json, sys, os
sys.path.insert(0, os.path.dirname(__file__))
from mutants import MUTANTS
res = json.load(open(os.path.join(os.path.dirname(__file__), 'results.json')))
commit = sys.argv[1]
lines = ['# ADR-073 M1: mutation evidence', '',
         'Each mutant removes or breaks one rule of ADR-073 in the implementation at `%s`; the tests named for it are' % commit,
         'run on the mutated code and must fail. Produced by applying each mutant to a clean worktree, running',
         '`./gradlew <module>:test --tests <class>`, reading the JUnit reports and restoring the code',
         '(the runner and the mutant definitions are in `qa/adr073/mutants/`).', '',
         '| Mutant | Invariant | Rule removed | Tests run | Failing tests | Killed |', '|---|---|---|---|---|---|']
for m in MUTANTS:
    r = res.get(m['id'])
    if not r:
        lines.append('| %s | %s | %s | not run | | |' % (m['id'], m['inv'], m['what']))
        continue
    run_text = '; '.join('%s (%d)' % (x['class'], x['tests']) for x in r['runs'])
    failing = sum(len(x['failed']) for x in r['runs'])
    names = '; '.join('%s.%s' % (x['class'], f['test']) for x in r['runs'] for f in x['failed'])
    killed = 'yes' if failing > 0 and all(x['compiled'] for x in r['runs']) else 'NO'
    lines.append('| %s | %s | %s | %s | %d: %s | %s |' % (m['id'], m['inv'], m['what'], run_text, failing,
                                                            names.replace('()', ''), killed))
lines += ['', '## First failure message per mutant', '']
for m in MUTANTS:
    r = res.get(m['id'])
    if not r:
        continue
    for x in r['runs']:
        if x['failed']:
            f = x['failed'][0]
            lines.append('- **%s** `%s.%s`: %s' % (m['id'], x['class'], f['test'], f['message'].replace('|', '/')))
            break
open(sys.argv[2], 'w').write('\n'.join(lines) + '\n')
