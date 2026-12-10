import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import * as Urls from "metabase/urls";
import type { TestFixtureId } from "metabase-types/api";

type TestFixtureTabsProps = {
  fixtureId: TestFixtureId;
};

export function TestFixtureTabs({ fixtureId }: TestFixtureTabsProps) {
  const tabs: PillTab[] = [
    { label: t`Rows`, to: Urls.dataStudioTestFixture(fixtureId) },
    { label: t`Used by`, to: Urls.dataStudioTestFixtureTests(fixtureId) },
  ];
  return <PillTabNavigation tabs={tabs} />;
}
