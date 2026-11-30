import rule from "../eslint-plugin-metabase/rules/no-fixed-legacy-icon";

import { createRuleTester } from "./rule-tester";

createRuleTester().run("no-fixed-legacy-icon", rule, {
  valid: [
    'import { Icon } from "metabase/ui"; <Icon name={iconName} />;',
    'import { Icon } from "other-library"; <Icon name="table" />;',
    'import { Icon } from "metabase/ui"; function Example(Icon) { return <Icon name="table" />; }',
    'import { StaticIcon } from "metabase/ui/icons/StaticIcon"; <StaticIcon name="table" component={TableIcon} />;',
  ],
  invalid: [
    'import { Icon } from "metabase/ui"; <Icon name="table" />;',
    'import { Icon as LegacyIcon } from "metabase/ui"; <LegacyIcon name={"table"} />;',
    'import { Icon } from "metabase/ui/components/icons/Icon"; <Icon name={`table`} />;',
  ].map((code) => ({ code, errors: [{ messageId: "fixedName" }] })),
});
