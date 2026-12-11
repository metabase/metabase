import { t } from "ttag";

import { getHelpText } from "metabase/querying/expressions";
import { Box, Stack } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { FunctionHelpBody, FunctionSignature } from "../../FunctionHelp";

import S from "./FunctionDetail.module.css";

const EXAMPLE_PRINT_WIDTH = 40;

type FunctionDetailProps = {
  name: Lib.DefinedClauseName;
  database: Pick<Database, "engine" | "features">;
  reportTimezone?: string;
  isSupported: boolean;
};

export function FunctionDetail({
  name,
  database,
  reportTimezone,
  isSupported,
}: FunctionDetailProps) {
  const helpText = getHelpText(name, database, reportTimezone);
  if (helpText === null) {
    return null;
  }

  return (
    <Stack
      gap="lg"
      px="xl"
      pb="xl"
      fz="md"
      lh="1.25rem"
      c="text-primary"
      data-testid="expression-list-function-detail"
    >
      {!isSupported && (
        <Box className={S.notice} px="md" py="sm" c="text-secondary">
          {t`This database doesn't support ${helpText.displayName}.`}
        </Box>
      )}

      <Box className={S.signature} pb="lg" fz="md" c="text-secondary">
        <FunctionSignature
          displayName={helpText.displayName}
          args={helpText.args}
          argClassName={S.argName}
        />
      </Box>

      <FunctionHelpBody
        helpText={helpText}
        printWidth={EXAMPLE_PRINT_WIDTH}
        classNames={{
          arg: S.argName,
          arguments: S.arguments,
          link: S.learnMore,
          text: S.text,
          example: S.example,
          exampleTitle: S.exampleTitle,
        }}
      />
    </Stack>
  );
}
