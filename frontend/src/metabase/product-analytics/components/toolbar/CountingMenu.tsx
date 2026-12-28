import { match } from "ts-pattern";
import { t } from "ttag";

import { Button, Icon, Menu } from "metabase/ui";
import type { IconName, ProductAnalysisCounting } from "metabase-types/api";

import S from "./CountingMenu.module.css";

const getButtonLabel = (counting: ProductAnalysisCounting): string =>
  match(counting)
    .with("person", () => t`Count people`)
    .with("session", () => t`Count sessions`)
    .with("event", () => t`Count events`)
    .exhaustive();

export const getCountingName = (counting: ProductAnalysisCounting): string =>
  match(counting)
    .with("person", () => t`People`)
    .with("session", () => t`Sessions`)
    .with("event", () => t`Events`)
    .exhaustive();

const COUNTING_ICONS: Record<ProductAnalysisCounting, IconName> = {
  person: "person",
  session: "clock",
  event: "calendar",
};

type CountingMenuProps = {
  value: ProductAnalysisCounting;
  options: readonly ProductAnalysisCounting[];
  onChange: (value: ProductAnalysisCounting) => void;
};

/** What the analysis counts. With one option, it can't be changed. */
export const CountingMenu = ({
  value,
  options,
  onChange,
}: CountingMenuProps) => {
  const label = getButtonLabel(value);
  const icon = <Icon name={COUNTING_ICONS[value]} aria-hidden />;

  if (options.length <= 1) {
    return (
      <Button
        className={S.static}
        component="div"
        variant="default"
        leftSection={icon}
      >
        {label}
      </Button>
    );
  }
  return (
    <Menu>
      <Menu.Target>
        <Button variant="default" leftSection={icon}>
          {label}
        </Button>
      </Menu.Target>
      <Menu.Dropdown>
        {options.map((option) => (
          <Menu.Item
            key={option}
            leftSection={<Icon name={COUNTING_ICONS[option]} aria-hidden />}
            onClick={() => onChange(option)}
          >
            {getCountingName(option)}
          </Menu.Item>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
};
