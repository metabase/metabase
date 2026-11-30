import { type KeyboardEvent, useEffect, useState } from "react";
import { t } from "ttag";

import { entityIdApi } from "metabase/api/entity-id";
import { getItemFromLink } from "metabase/embedding/permission-preview/item";
import { useDispatch, useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Icon, Loader, TextInput } from "metabase/ui";
import {
  type BaseEntityId,
  isBaseEntityID,
} from "metabase-types/api/entity-id";

const ENTITY_TYPES = ["card", "dashboard", "collection"] as const;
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
 * in it: a Metabase link or path, an entity ID, or a numeric ID.
 */
export function AddressBox({ linkText, frameKey, onOpen }: AddressBoxProps) {
  const dispatch = useDispatch();
  const applicationName = useSelector(getApplicationName);
  const [draft, setDraft] = useState(linkText);
  const [error, setError] = useState<string | null>(null);
  const [isResolving, setIsResolving] = useState(false);

  useEffect(() => {
    setDraft(linkText);
    setError(null);
  }, [linkText, frameKey]);

  const notALinkError = t`Paste a ${applicationName} link, an entity ID, or a numeric ID.`;

  async function open() {
    const text = draft.trim();
    setError(null);

    if (NUMERIC_ID_PATTERN.test(text)) {
      onOpen(`question/${text}`);
    } else if (isBaseEntityID(text)) {
      await openEntityId(text);
    } else {
      const item = getItemFromLink(text);
      if (item) {
        onOpen(item);
      } else {
        setError(notALinkError);
      }
    }
  }

  async function openEntityId(entityId: BaseEntityId) {
    setIsResolving(true);
    // One request per kind: the answer is keyed by entity ID, so one request
    // for every kind would let a kind with no match replace the one with it.
    const results = await Promise.all(
      ENTITY_TYPES.map((type) =>
        dispatch(
          entityIdApi.endpoints.translateEntityId.initiate(
            { [type]: [entityId] },
            { subscribe: false },
          ),
        ),
      ),
    );
    setIsResolving(false);

    const found = results
      .map((result) => result.data?.[entityId])
      .find((answer) => answer?.status === "ok");

    if (found?.type === "card") {
      onOpen(`question/${found.id}`);
    } else if (found) {
      setError(notALinkError);
    } else {
      setError(t`No question, dashboard, or collection has this entity ID.`);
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
      placeholder={t`Paste a link, entity ID, or ID`}
      leftSection={<Icon name="link" />}
      rightSection={
        isResolving ? (
          <Loader size="xs" />
        ) : (
          <Icon name="enter_or_return" c="text-secondary" />
        )
      }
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
