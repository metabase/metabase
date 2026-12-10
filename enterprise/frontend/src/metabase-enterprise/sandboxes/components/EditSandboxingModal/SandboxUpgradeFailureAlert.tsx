import { match } from "ts-pattern";
import { t } from "ttag";

import { Alert, Button, Icon, Loader, Stack, Text } from "metabase/ui";
import type {
  SandboxSourceQuestion,
  SandboxUpgradeFailure,
} from "metabase-types/api";

export const getUpgradeFailureReason = (failure: SandboxUpgradeFailure) =>
  match(failure)
    .with(
      { reason: "missing-question" },
      ({ card_id }) =>
        t`The question reads question ${card_id}, which no longer exists.`,
    )
    .with({ reason: "circular-reference" }, ({ card_ids }) => {
      const ids = card_ids.join(", ");
      return t`These questions read each other in a circle: ${ids}.`;
    })
    .with({ reason: "missing-snippet" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`The question’s SQL uses ${tag}, and that snippet no longer exists.`;
    })
    .with({ reason: "circular-snippet" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`The snippet ${tag} includes itself.`;
    })
    .with({ reason: "undefined-card-tag" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`A snippet refers to a question with ${tag}, and the question’s own SQL has no such reference.`;
    })
    .with(
      { reason: "malformed-template" },
      () =>
        t`The question’s SQL, or the SQL of a snippet it uses, has variables or optional clauses that can’t be read.`,
    )
    .with(
      { reason: "snippet-changes-template" },
      () =>
        t`A snippet changes the question’s variables or optional clauses when its SQL is put in place of its tag, through a comment or “]]” in its text.`,
    )
    .with(
      { reason: "invalid-segment-or-measure" },
      () =>
        t`The question uses a segment or a measure that can’t be copied into its query.`,
    )
    .with(
      { reason: "column-types-mismatch" },
      () =>
        t`The question returns a column whose type differs from the type of the table’s column of the same name.`,
    )
    .with(
      { reason: "other-database" },
      () => t`The question queries a database other than the table’s.`,
    )
    .with(
      { reason: "unexpected-error" },
      () => t`An unexpected error stopped the copy.`,
    )
    .exhaustive();

type SandboxUpgradeFailureAlertProps = {
  /** `undefined` while the reason loads, and when it can't be loaded. */
  failure: SandboxUpgradeFailure | undefined;
  /** Why the reason can't be loaded. */
  failureError?: string;
  isLoadingFailure?: boolean;
  /** Whether the sandbox has attribute remappings, which a copy keeps and a new query does not. */
  hasRemappings: boolean;
  isCopying: boolean;
  onCopyAgain: (question: SandboxSourceQuestion) => void;
};

export const SandboxUpgradeFailureAlert = ({
  failure,
  failureError,
  isLoadingFailure = false,
  hasRemappings,
  isCopying,
  onCopyAgain,
}: SandboxUpgradeFailureAlertProps) => {
  const question = failure?.source_question;
  const questionName = question?.name;

  return (
    <Alert
      color="error"
      icon={<Icon name="warning" />}
      title={t`This sandbox needs a query`}
    >
      <Stack gap="sm" align="flex-start">
        <Text>
          {t`Sandboxes now keep their own copies of the questions they use. The upgrade couldn’t copy the question this sandbox used, so the sandbox has no query. This group can’t query this table until you give the sandbox a query or a column filter and save your changes.`}
        </Text>
        {isLoadingFailure && <Loader size="sm" />}
        {failureError != null && (
          <>
            <Text>{t`We couldn’t load the reason the copy failed.`}</Text>
            <Text c="text-secondary">{failureError}</Text>
          </>
        )}
        {failure != null && (
          <>
            <Text>
              {question != null
                ? t`The question was “${questionName}”.`
                : t`The question has since been deleted.`}{" "}
              {getUpgradeFailureReason(failure)}
            </Text>
            <Text c="text-secondary">{t`Error details: ${failure.message}`}</Text>
            <Text fw="bold">
              {question != null
                ? t`To repair this sandbox, fix “${questionName}” and copy it again, write a new query with “New query”, or choose “Filter by a column in the table”.`
                : t`To repair this sandbox, write a new query with “New query”, or choose “Filter by a column in the table”.`}
            </Text>
            {hasRemappings && (
              <Text>
                {question != null
                  ? t`Copying the question again keeps this sandbox’s attribute remappings. A new query starts without them.`
                  : t`A new query starts without this sandbox’s attribute remappings.`}
              </Text>
            )}
            {question != null && (
              <Button
                size="compact-sm"
                loading={isCopying}
                onClick={() => onCopyAgain(question)}
              >
                {t`Copy “${questionName}” again`}
              </Button>
            )}
          </>
        )}
      </Stack>
    </Alert>
  );
};
