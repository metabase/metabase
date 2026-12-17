import { useState } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { Button, Icon, Modal, Text, Textarea } from "metabase/ui";

type CopyFailureButtonProps = {
  text: string;
};

export function CopyFailureButton({ text }: CopyFailureButtonProps) {
  const [sendToast] = useToast();
  const [status, setStatus] = useState<"idle" | "copying" | "error">("idle");
  const label = t`Copy prompt to fix`;

  const handleCopy = async () => {
    setStatus("copying");
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      setStatus("error");
      return;
    }
    setStatus("idle");
    sendToast({
      message: t`Prompt copied. Paste it into your coding assistant.`,
    });
  };

  return (
    <>
      <Button
        size="sm"
        loading={status === "copying"}
        leftSection={<Icon name="copy" size={12} aria-hidden />}
        onClick={handleCopy}
      >
        {label}
      </Button>
      {status === "error" && (
        <Modal opened title={label} onClose={() => setStatus("idle")}>
          <Text role="alert">{t`Couldn’t copy the prompt. Select the text and copy it manually.`}</Text>
          <Textarea
            aria-label={t`Prompt`}
            mt="md"
            variant="read-only"
            readOnly
            autosize
            maxRows={10}
            value={text}
            onFocus={(event) => event.currentTarget.select()}
          />
        </Modal>
      )}
    </>
  );
}
