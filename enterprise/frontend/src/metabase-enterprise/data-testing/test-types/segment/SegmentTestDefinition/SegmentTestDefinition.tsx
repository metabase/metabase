import { t } from "ttag";

import type { SegmentTest } from "metabase-types/api";

import { DataTestInputsSection } from "../../../components/DataTestInputsSection";
import { DataTestNowSection } from "../../../components/DataTestNowSection";
import { DataTestOutputSection } from "../../../components/DataTestOutputSection";

type SegmentTestDefinitionProps = {
  test: SegmentTest;
};

export function SegmentTestDefinition({ test }: SegmentTestDefinitionProps) {
  return (
    <>
      <DataTestNowSection
        description={t`The segment reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`}
        now={test.now}
      />
      <DataTestInputsSection
        description={t`The segment reads this test data instead of the real tables.`}
        inputs={test.inputs}
      />
      <DataTestOutputSection
        description={t`Checks on the rows the segment matches.`}
        expectations={test.expectations}
      />
    </>
  );
}
