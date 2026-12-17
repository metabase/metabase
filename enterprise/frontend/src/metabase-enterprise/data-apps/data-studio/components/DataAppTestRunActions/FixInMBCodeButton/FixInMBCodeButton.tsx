import { t } from "ttag";

import { Button, Icon } from "metabase/ui";

const MAX_MB_CODE_URL_LENGTH = 8192;

type FixInMBCodeButtonProps = {
  prompt: string;
};

export function FixInMBCodeButton({ prompt }: FixInMBCodeButtonProps) {
  const draft = prompt.replace(/[\p{Cc}\p{Bidi_Control}]/gu, (char) =>
    char === "\n" ? char : "",
  );
  if (!draft.trim() || !draft.isWellFormed()) {
    return null;
  }
  const href = `mbcode://chat?prompt=${encodeURIComponent(draft)}`;
  if (href.length > MAX_MB_CODE_URL_LENGTH) {
    return null;
  }

  return (
    <Button
      component="a"
      href={href}
      title={t`Open an editable draft in MB Code`}
      variant="filled"
      size="sm"
      rightSection={<Icon name="external" size={12} aria-hidden />}
    >
      {t`Fix in MB Code`}
    </Button>
  );
}
