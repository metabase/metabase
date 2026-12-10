import { type Ref, forwardRef } from "react";
import { t } from "ttag";

import { Icon, UnstyledButton } from "metabase/ui";

import S from "./ExpressionAddButton.module.css";

type ExpressionAddButtonProps = {
  onClick: () => void;
};

export const ExpressionAddButton = forwardRef(function ExpressionAddButton(
  { onClick }: ExpressionAddButtonProps,
  ref: Ref<HTMLButtonElement>,
) {
  return (
    <UnstyledButton
      ref={ref}
      className={S.button}
      aria-label={t`Add a custom column`}
      onClick={onClick}
    >
      <Icon name="add" size={16} />
    </UnstyledButton>
  );
});
