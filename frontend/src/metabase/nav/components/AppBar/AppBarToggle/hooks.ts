import { useHover } from "@mantine/hooks";
import { useEffect, useState } from "react";

import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";

type UseAppBarToggleOpts = {
  onToggleClick?: () => void;
};

export function useAppBarToggle({ onToggleClick }: UseAppBarToggleOpts) {
  const [disableTooltip, setDisableTooltip] = useState(false);
  const { hovered, ref: hoverRef } = useHover<HTMLDivElement>();
  useEffect(() => {
    if (!hovered) {
      setDisableTooltip(false);
    }
  }, [hovered]);
  const handleToggleClick = () => {
    setDisableTooltip(true);
    onToggleClick?.();
  };
  useRegisterShortcut([{ id: "toggle-navbar", perform: handleToggleClick }]);
  return { disableTooltip, hoverRef, handleToggleClick };
}
