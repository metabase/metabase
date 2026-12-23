import { useDisclosure } from "@mantine/hooks";
import { useCallback } from "react";

type UseAppBarMobileSearchOpts = {
  onCloseNavbar: () => void;
};

export function useAppBarMobileSearch({
  onCloseNavbar,
}: UseAppBarMobileSearchOpts) {
  const [isSearchActive, { open, close: handleSearchInactive }] =
    useDisclosure();
  const handleSearchActive = useCallback(() => {
    open();
    onCloseNavbar();
  }, [open, onCloseNavbar]);
  return { isSearchActive, handleSearchActive, handleSearchInactive };
}
