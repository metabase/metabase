import { useDidUpdate, useDisclosure } from "@mantine/hooks";
import { useRef, useState } from "react";

import { useKeyboardShortcut } from "metabase/common/hooks/use-keyboard-shortcut";
import { useOnClickOutside } from "metabase/common/hooks/use-on-click-outside";
import { getSearchTextFromLocation } from "metabase/common/search";
import { useLocation, useNavigationType } from "metabase/router";

const ALLOWED_SEARCH_FOCUS_ELEMENTS = new Set(["BODY", "A"]);

export function useSearchText() {
  const location = useLocation();
  const [searchText, setSearchText] = useState(() =>
    getSearchTextFromLocation(location),
  );

  useDidUpdate(
    () => setSearchText(getSearchTextFromLocation(location)),
    [location.pathname],
  );

  return { searchText, setSearchText };
}

type UseSearchActivityOpts = {
  onActive: () => void;
  onInactive: () => void;
};

export function useSearchActivity({
  onActive,
  onInactive,
}: UseSearchActivityOpts) {
  const location = useLocation();
  const navigationType = useNavigationType();
  const containerRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const [isActive, { open, close: deactivate }] = useDisclosure();

  const activate = () => {
    inputRef.current?.focus();
    open();
  };

  useOnClickOutside(containerRef, deactivate);
  useKeyboardShortcut("Escape", deactivate);
  useKeyboardShortcut("/", () => {
    if (
      ALLOWED_SEARCH_FOCUS_ELEMENTS.has(document.activeElement?.tagName ?? "")
    ) {
      activate();
    }
  });

  useDidUpdate(() => {
    if (isActive) {
      onActive();
    } else {
      onInactive();
    }
  }, [isActive]);

  useDidUpdate(() => {
    if (navigationType !== "REPLACE") {
      deactivate();
    }
  }, [location]);

  return { containerRef, inputRef, isActive, activate, deactivate };
}
