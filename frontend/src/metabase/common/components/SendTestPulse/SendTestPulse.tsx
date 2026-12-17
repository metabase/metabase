import type { JSX } from "react";
import { t } from "ttag";

import { ActionButton } from "metabase/common/components/ActionButton";

type SendTestPulseProps = {
  testPulse: () => Promise<unknown>;
  disabled: boolean;
  normalText: string;
  successText: string;
};

export function SendTestPulse({
  testPulse,
  disabled,
  normalText,
  successText,
}: SendTestPulseProps): JSX.Element {
  return (
    <ActionButton
      actionFn={testPulse}
      disabled={disabled}
      normalText={normalText}
      activeText={t`Sending…`}
      failedText={t`Sending failed`}
      successText={successText}
    />
  );
}
