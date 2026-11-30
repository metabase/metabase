import { type KeyboardEvent, useEffect, useState } from "react";
import { t } from "ttag";

import { getItemFromLink } from "metabase/embedding/permission-preview/item";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Icon, TextInput } from "metabase/ui";

const NUMERIC_ID_PATTERN = /^\d+$/;

interface AddressBoxProps {
  /** The path of what the frame shows, such as `/question/12`. */
  linkText: string;
  /** Changes each time the frame loads, even at the same path. */
  frameKey: string | null;
  /** Called with the question to open (`question/12`). */
  onOpen: (item: string) => void;
}

/**
 * Shows the path of what the frame shows, and opens the question that is typed
 * in it: a Metabase link or path, or a numeric ID.
 */
export function AddressBox({ linkText, frameKey, onOpen }: AddressBoxProps) {
  const applicationName = useSelector(getApplicationName);
  const [draft, setDraft] = useState(linkText);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setDraft(linkText);
    setError(null);
  }, [linkText, frameKey]);

  const notALinkError = t`Paste a ${applicationName} link or a numeric ID.`;

  function open() {
    const text = draft.trim();
    setError(null);

    if (NUMERIC_ID_PATTERN.test(text)) {
      onOpen(`question/${text}`);
    } else {
      const item = getItemFromLink(text);
      if (item) {
        onOpen(item);
      } else {
        setError(notALinkError);
      }
    }
  }

  function handleKeyDown(event: KeyboardEvent<HTMLInputElement>) {
    if (event.key === "Enter") {
      open();
    }
  }

  return (
    <TextInput
      flex="1 1 auto"
      miw="12rem"
      styles={{
        input: { fontSize: "var(--mantine-font-size-xs)" },
        error: {
          fontSize: "var(--mantine-font-size-sm)",
          color: "var(--mb-color-feedback-negative)",
          marginTop: "var(--mantine-spacing-xxs)",
        },
      }}
      aria-label={t`Address`}
      placeholder={t`Paste a link or ID`}
      leftSection={<Icon name="link" />}
      rightSection={<Icon name="enter_or_return" c="text-secondary" />}
      error={error}
      value={draft}
      onChange={(event) => {
        setDraft(event.currentTarget.value);
        setError(null);
      }}
      onKeyDown={handleKeyDown}
    />
  );
}
