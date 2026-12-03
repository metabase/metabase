import cx from "classnames";

import { Icon, UnstyledButton } from "metabase/ui";

import RefreshOptionS from "./RefreshOption.module.css";

export const RefreshOption = ({
  name,
  period,
  selected,
  onClick,
}: {
  name: string;
  period: number | null;
  selected: boolean;
  onClick: () => void;
}) => (
  <li>
    <UnstyledButton
      type="button"
      w="100%"
      className={cx(RefreshOptionS.RefreshOptionItem, {
        [RefreshOptionS.Selected]: selected,
        [RefreshOptionS.Enabled]: period != null,
      })}
      aria-current={selected || undefined}
      onClick={onClick}
    >
      <Icon
        aria-hidden
        className={RefreshOptionS.RefreshOptionIcon}
        name="check"
      />
      {name}
    </UnstyledButton>
  </li>
);
