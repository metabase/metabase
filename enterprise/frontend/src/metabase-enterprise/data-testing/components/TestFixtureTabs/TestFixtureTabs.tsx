import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import * as Urls from "metabase/urls";
import type { TestFixture } from "metabase-types/api";

type TestFixtureTabsProps = {
  fixture: TestFixture;
};

export function TestFixtureTabs({ fixture }: TestFixtureTabsProps) {
  const tabs: PillTab[] = [
    { label: t`Rows`, to: Urls.dataStudioTestFixture(fixture) },
    { label: t`Used by`, to: Urls.dataStudioTestFixtureTests(fixture) },
  ];
  return <PillTabNavigation tabs={tabs} />;
}
