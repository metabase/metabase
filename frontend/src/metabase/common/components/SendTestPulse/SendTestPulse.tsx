import { type JSX, useState } from "react";
import { t } from "ttag";

import { ActionButton } from "metabase/common/components/ActionButton";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import type { SendNotificationResponse } from "metabase-types/api";

type SendTestPulseProps = {
  testPulse: () => Promise<SendNotificationResponse | undefined>;
  disabled: boolean;
  normalText: string;
  successText: string;
};

/**
 * Sends a subscription once. A send the server skips, like one of empty
 * results, shows a warning with the reason instead of the success text.
 */
export function SendTestPulse({
  testPulse,
  disabled,
  normalText,
  successText,
}: SendTestPulseProps): JSX.Element {
  const dispatch = useDispatch();
  // a new key remounts the button, back to its normal text
  const [buttonKey, setButtonKey] = useState(0);

  const handleSend = async () => {
    const result = await testPulse();
    if (result?.status === "skipped") {
      dispatch(
        addUndo({
          variant: "warning",
          message: result.skip_reason
            ? t`No subscription to send (${result.skip_reason})`
            : t`No subscription to send.`,
        }),
      );
      setButtonKey((key) => key + 1);
    }
  };

  return (
    <ActionButton
      key={buttonKey}
      actionFn={handleSend}
      disabled={disabled}
      normalText={normalText}
      activeText={t`Sending…`}
      failedText={t`Sending failed`}
      successText={successText}
    />
  );
}
