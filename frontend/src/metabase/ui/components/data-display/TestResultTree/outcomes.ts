import { msgid, ngettext, t } from "ttag";

export type TestResultOutcome =
  | "passed"
  | "failed"
  | "error"
  | "running"
  | "none";

export interface TestResultSet {
  /** One outcome per test before filtering. Omit items that aren't tests. */
  outcomes: readonly TestResultOutcome[];
  incomplete?: boolean;
  loading?: boolean;
}

export function getResultSummary({
  outcomes,
  incomplete,
  loading,
}: TestResultSet) {
  const counts = { passed: 0, failed: 0, error: 0, running: 0, none: 0 };
  for (const outcome of outcomes) {
    counts[outcome]++;
  }
  const total = outcomes.length;
  const { passed, failed, error, running, none } = counts;
  const percent =
    loading || incomplete || passed + failed + error === 0
      ? undefined
      : passed === total
        ? 100
        : Math.min(99, Math.round((100 * passed) / total));

  function status(outcome: TestResultOutcome, title: string, label: string) {
    return { outcome, title, label, counts, total, percent };
  }
  if (loading) {
    return status("running", t`Loading…`, t`Loading…`);
  }
  const fraction = t`${passed}/${total} passed`;
  if (failed) {
    return status(
      "failed",
      ngettext(msgid`${failed} test failed`, `${failed} tests failed`, failed),
      incomplete ? t`Failed` : fraction,
    );
  }
  if (error) {
    return status(
      "error",
      ngettext(msgid`${error} error`, `${error} errors`, error),
      t`Error`,
    );
  }
  if (running) {
    return status("running", t`Tests in progress`, t`In progress`);
  }
  if (incomplete) {
    return status("none", t`Results incomplete`, t`Partial`);
  }
  if (!total) {
    return status("none", t`No tests`, "");
  }
  if (none === total) {
    return status("none", t`No results yet`, t`No result`);
  }
  if (none) {
    return status("none", t`Some tests haven’t run`, fraction);
  }
  return status("passed", t`All tests passed`, fraction);
}
