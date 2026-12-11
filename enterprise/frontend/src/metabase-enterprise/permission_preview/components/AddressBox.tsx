import { type KeyboardEvent, useEffect, useState } from "react";
import { t } from "ttag";

import { getItemFromLink } from "metabase/embedding/permission-preview/item";
import { Icon, TextInput } from "metabase/ui";

interface AddressBoxProps {
  /** The path of what the frame shows, such as `/question/12`. */
  linkText: string;
  /** Changes each time the frame loads, even at the same path. */
  frameKey: string | null;
  /** Called with the item to open (`dashboard/12`) and the box's text for it. */
  onOpen: (item: string, linkText: string) => void;
}

/**
 * Shows the path of what the frame shows, and opens the Metabase link or path
 * typed in it. It shows no errors: the frame says when there is nothing to show.
 */
export function AddressBox({ linkText, frameKey, onOpen }: AddressBoxProps) {
  const [draft, setDraft] = useState(linkText);

  useEffect(() => {
    setDraft(linkText);
  }, [linkText, frameKey]);

  function handleKeyDown(event: KeyboardEvent<HTMLInputElement>) {
    if (event.key !== "Enter") {
      return;
    }
    const text = draft.trim();

    onOpen(getItemFromLink(text), text);
  }

  return (
    <TextInput
      flex="1 1 auto"
      miw="12rem"
      styles={{ input: { fontSize: "var(--mantine-font-size-xs)" } }}
      aria-label={t`Address`}
      placeholder={t`Paste a link`}
      leftSection={<Icon name="link" />}
      rightSection={<Icon name="enter_or_return" c="text-secondary" />}
      value={draft}
      onChange={(event) => setDraft(event.currentTarget.value)}
      onKeyDown={handleKeyDown}
    />
  );
}
