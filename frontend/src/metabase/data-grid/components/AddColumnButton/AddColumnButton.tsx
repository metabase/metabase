import cx from "classnames";
import { type HTMLAttributes, forwardRef, memo, useLayoutEffect } from "react";
import { t } from "ttag";

import { Button, Icon } from "metabase/ui";

import S from "./AddColumnButton.module.css";

interface AddColumnButtonProps extends HTMLAttributes<HTMLButtonElement> {
  isSticky?: boolean;
  marginRight?: number;
}

export const AddColumnButton = memo(
  forwardRef<HTMLButtonElement, AddColumnButtonProps>(function AddColumnButton(
    { isSticky, marginRight, onClick },
    ref,
  ) {
    // Preserve button focus after new column is added
    useLayoutEffect(() => {
      if (!ref || typeof ref === "function") {
        return;
      }
      const button = ref.current;
      const focusShownButton = () => ref.current?.focus();
      return () => {
        if (button && button === document.activeElement) {
          queueMicrotask(focusShownButton);
        }
      };
    }, [ref]);

    return (
      <div
        className={cx(S.root, { [S.sticky]: isSticky })}
        style={{ marginRight }}
      >
        <Button
          ref={ref}
          variant="light"
          size="sm"
          leftSection={<Icon name="add" />}
          title={t`Add column`}
          aria-label={t`Add column`}
          onClick={onClick}
        />
      </div>
    );
  }),
);
