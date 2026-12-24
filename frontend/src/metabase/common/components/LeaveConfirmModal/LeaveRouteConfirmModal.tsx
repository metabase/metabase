import { useEffect } from "react";
import { usePrevious } from "react-use";

import { useConfirmRouteLeaveModal } from "metabase/common/hooks/use-confirm-route-leave-modal";
import type { Location, NavigationType } from "metabase/router";

import { LeaveConfirmModal } from "./LeaveConfirmModal";

interface LeaveRouteConfirmModalProps {
  isEnabled: boolean;
  isLocationAllowed?: (location?: Location) => boolean;
  isBlocking?: (
    location: Location | undefined,
    historyAction: NavigationType,
  ) => boolean;
  checksOwnRoute?: () => boolean;
  onConfirm?: () => void;
  onClose?: () => void;
  onOpenChange?: (opened: boolean) => void;
}

export const LeaveRouteConfirmModal = ({
  isEnabled,
  isLocationAllowed,
  isBlocking,
  checksOwnRoute,
  onConfirm,
  onClose,
  onOpenChange,
}: LeaveRouteConfirmModalProps) => {
  const { opened, close, confirm } = useConfirmRouteLeaveModal({
    isEnabled,
    isLocationAllowed,
    isBlocking,
    checksOwnRoute,
  });
  const previousIsOpened = usePrevious(opened);

  useEffect(() => {
    if (previousIsOpened !== opened) {
      onOpenChange?.(opened);
    }
  }, [opened, previousIsOpened, onOpenChange]);

  const handleConfirm = () => {
    confirm();
    onConfirm?.();
  };

  const handleClose = () => {
    close();
    onClose?.();
  };

  return (
    <LeaveConfirmModal
      onConfirm={handleConfirm}
      onClose={handleClose}
      opened={opened}
    />
  );
};
