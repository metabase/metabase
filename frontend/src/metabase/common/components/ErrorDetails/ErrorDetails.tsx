import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { UnstyledButton } from "metabase/ui";

import { ErrorBox } from "./ErrorBox";
import type { ErrorDetailsProps } from "./types";

export function ErrorDetails({
  details,
  centered,
  className,
  errorBoxClassName,
}: ErrorDetailsProps) {
  const [showError, setShowError] = useState(false);

  if (!details) {
    return null;
  }

  function toggleShowError() {
    setShowError((showError) => !showError);
  }

  return (
    <div className={className}>
      <div className={centered ? CS.textCentered : CS.textLeft}>
        <UnstyledButton
          display="inline-block"
          className={CS.link}
          aria-expanded={showError}
          onClick={toggleShowError}
        >
          {showError ? t`Hide error details` : t`Show error details`}
        </UnstyledButton>
      </div>
      <div
        style={{ display: showError ? "inherit" : "none" }}
        className={cx(CS.pt3, centered ? CS.textCentered : CS.textLeft)}
      >
        <h2>{t`Here's the full error message`}</h2>
        <ErrorBox className={errorBoxClassName}>{details}</ErrorBox>
      </div>
    </div>
  );
}
