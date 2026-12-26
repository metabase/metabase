import { t } from "ttag";

import type { CardTest } from "metabase-types/api";

import { DataTestInputsSection } from "../../../components/DataTestInputsSection";
import { DataTestNowSection } from "../../../components/DataTestNowSection";
import { DataTestOutputSection } from "../../../components/DataTestOutputSection";

type CardTestDefinitionProps = {
  readonly test: CardTest;
};

export function CardTestDefinition({ test }: CardTestDefinitionProps) {
  return (
    <>
      <DataTestNowSection
        description={t`The query reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`}
        now={test.now}
      />
      <DataTestInputsSection
        description={t`The query reads this test data instead of the real tables.`}
        inputs={test.inputs}
      />
      <DataTestOutputSection
        description={t`Checks on the rows the query returns.`}
        expectations={test.expectations}
      />
    </>
  );
}
