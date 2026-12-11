import { t } from "ttag";

import type { MeasureTest } from "metabase-types/api";

import { DataTestInputsSection } from "../../../components/DataTestInputsSection";
import { DataTestNowSection } from "../../../components/DataTestNowSection";
import { DataTestOutputSection } from "../../../components/DataTestOutputSection";

type MeasureTestDefinitionProps = {
  readonly test: MeasureTest;
};

export function MeasureTestDefinition({ test }: MeasureTestDefinitionProps) {
  return (
    <>
      <DataTestNowSection
        description={t`The measure reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`}
        now={test.now}
      />
      <DataTestInputsSection
        description={t`The measure reads this test data instead of the real tables.`}
        inputs={test.inputs}
      />
      <DataTestOutputSection
        description={t`Checks on the value the measure computes.`}
        expectations={test.expectations}
      />
    </>
  );
}
