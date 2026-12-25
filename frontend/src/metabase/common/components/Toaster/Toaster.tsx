import type { JSX } from "react";
import { useEffect, useState } from "react";
import { t } from "ttag";

import { Box, Portal, Toast, type ToastProps } from "metabase/ui";

import S from "./Toaster.module.css";

export interface ToasterProps extends ToastProps {
  isShown: boolean;
  fixed?: boolean;
  onConfirm: () => void;
  onDismiss: () => void;
}

export const Toaster = ({
  confirmText = t`Turn on`,
  isShown,
  fixed,
  ...toastProps
}: ToasterProps): JSX.Element | null => {
  const [open, setOpen] = useState(false);
  const [render, setRender] = useState(false);

  useEffect(() => {
    if (isShown) {
      setRender(true);
      setTimeout(() => {
        setOpen(true);
      }, 100);
    } else {
      setOpen(false);
      setTimeout(() => {
        setRender(false);
      }, 300);
    }
  }, [isShown]);

  return render ? (
    <Portal>
      <Box
        className={S.toaster}
        data-show={open || undefined}
        data-fixed={fixed || undefined}
      >
        <Toast confirmText={confirmText} {...toastProps} />
      </Box>
    </Portal>
  ) : null;
};
