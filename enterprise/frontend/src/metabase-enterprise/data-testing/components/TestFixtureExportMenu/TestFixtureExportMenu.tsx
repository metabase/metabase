import { t } from "ttag";

import { Button, Icon, Menu } from "metabase/ui";
import { openSaveDialog } from "metabase/utils/dom";
import type { TestFixture } from "metabase-types/api";

import {
  formatFixtureAsCsv,
  formatFixtureAsJson,
  getFixtureDraft,
} from "../../test-fixtures";

type TestFixtureExportMenuProps = {
  fixture: TestFixture;
};

export function TestFixtureExportMenu({ fixture }: TestFixtureExportMenuProps) {
  const handleCsvExport = () =>
    openSaveDialog(
      `${fixture.name}.csv`,
      new Blob([formatFixtureAsCsv(getFixtureDraft(fixture))], {
        type: "text/csv",
      }),
    );

  const handleJsonExport = () =>
    openSaveDialog(
      `${fixture.name}.json`,
      new Blob([formatFixtureAsJson(fixture)], { type: "application/json" }),
    );

  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <Button leftSection={<Icon name="download" />}>{t`Export`}</Button>
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item onClick={handleCsvExport}>{t`CSV file`}</Menu.Item>
        <Menu.Item onClick={handleJsonExport}>{t`JSON file`}</Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
