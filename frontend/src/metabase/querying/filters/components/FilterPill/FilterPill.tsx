import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import type { HTMLAttributes, MouseEvent, Ref } from "react";
import { forwardRef } from "react";
import { t } from "ttag";

import { Flex, Icon, UnstyledButton } from "metabase/ui";

import S from "./FilterPill.module.css";

interface FilterPillProps extends HTMLAttributes<HTMLElement> {
  onRemoveClick?: () => void;
  readOnly?: boolean;
  variant?: "default" | "dashed";
}

export const FilterPill = forwardRef(function FilterPill(
  {
    children,
    className,
    onClick,
    onRemoveClick,
    readOnly,
    variant = "default",
    ...props
  }: FilterPillProps,
  ref: Ref<HTMLElement>,
) {
  const mergedRef = useMergedRef<HTMLElement>(ref);

  const pillClassName = cx(
    S.root,
    { [S.readOnly]: readOnly, [S.dashed]: variant === "dashed" },
    className,
  );

  if (!readOnly && !onRemoveClick && onClick !== undefined) {
    return (
      <UnstyledButton
        type="button"
        data-testid="filter-pill"
        {...props}
        ref={mergedRef}
        className={pillClassName}
        onClick={onClick}
      >
        {children}
      </UnstyledButton>
    );
  }

  const handleRemoveClick = (event: MouseEvent) => {
    event.stopPropagation();
    onRemoveClick?.();
  };

  return (
    <Flex
      data-testid="filter-pill"
      {...props}
      ref={mergedRef}
      className={pillClassName}
      onClick={onClick}
    >
      {children}
      {onRemoveClick && !readOnly && (
        <Icon
          className={S.icon}
          name="close"
          size={12}
          role="button"
          aria-label={t`Remove`}
          onClick={handleRemoveClick}
        />
      )}
    </Flex>
  );
});
