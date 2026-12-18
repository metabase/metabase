import type { BoxProps, ElementProps } from "@mantine/core";
import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { Button, type ButtonProps } from "../../buttons/Button";
import { Icon } from "../../icons";
import { Group } from "../../layout/Group";
import { Text, type TextProps } from "../../typography/Text";
import { Notification } from "../Notification";

import S from "./Toast.module.css";

export const TOAST_VARIANTS = ["neutral", "negative", "warning"] as const;

export type ToastVariant = (typeof TOAST_VARIANTS)[number];

interface ToastVariantStyles {
  messageColor: TextProps["c"];
  secondaryButtonVariant: ButtonProps["variant"];
  confirmButtonVariant: ButtonProps["variant"];
  confirmButtonColor: ButtonProps["color"];
}

const VARIANT_STYLES = {
  neutral: {
    messageColor: "tooltip-text",
    secondaryButtonVariant: "on-dark-secondary",
    confirmButtonVariant: "on-dark-primary",
    confirmButtonColor: undefined,
  },
  negative: {
    messageColor: "text-primary",
    secondaryButtonVariant: "default",
    confirmButtonVariant: "filled",
    confirmButtonColor: "negative",
  },
  warning: {
    messageColor: "text-primary",
    secondaryButtonVariant: "default",
    confirmButtonVariant: "filled",
    confirmButtonColor: "warning",
  },
} satisfies Record<ToastVariant, ToastVariantStyles>;

export interface ToastProps extends BoxProps, ElementProps<"div", "color"> {
  message: ReactNode;
  variant?: ToastVariant;
  leftSection?: ReactNode;
  rightSection?: ReactNode;
  confirmText?: string;
  confirmAriaLabel?: string;
  onConfirm?: () => void;
  secondaryText?: string;
  secondaryAriaLabel?: string;
  onSecondary?: () => void;
  canClose?: boolean;
  closeAriaLabel?: string;
  onDismiss?: () => void;
  "data-testid"?: string;
}

/**
 * A toast card: a message with an optional icon, up to two buttons and a close
 * button. It only renders the card, so the caller positions it, animates it,
 * dismisses it on a timer and announces it to screen readers.
 *
 * Each button renders only when it has both its text and its handler.
 */
export const Toast = ({
  message,
  variant = "neutral",
  leftSection,
  rightSection,
  confirmText,
  confirmAriaLabel,
  onConfirm,
  secondaryText,
  secondaryAriaLabel,
  onSecondary,
  canClose = true,
  closeAriaLabel = t`Close`,
  onDismiss,
  className,
  "data-testid": dataTestId = "toast",
  ...boxProps
}: ToastProps) => {
  const hasConfirm = Boolean(confirmText && onConfirm);
  const hasSecondary = Boolean(secondaryText && onSecondary);
  const hasActions = hasConfirm || hasSecondary || rightSection != null;
  const styles = VARIANT_STYLES[variant];

  return (
    <Notification
      className={cx(S.toast, className)}
      classNames={{
        icon: S.icon,
        body: S.body,
        closeButton: S.dismiss,
      }}
      data-testid={dataTestId}
      data-variant={variant}
      data-has-actions={hasActions || undefined}
      icon={leftSection}
      withBorder={false}
      withCloseButton={canClose}
      onClose={onDismiss}
      closeButtonProps={{
        "aria-label": closeAriaLabel,
        icon: <Icon name="close" size={12} />,
      }}
      {...boxProps}
    >
      <Group gap="xl" align="center" wrap="nowrap">
        <Text className={S.message} flex={1} c={styles.messageColor} fz="md">
          {message}
        </Text>
        {hasActions && (
          <Group gap="sm" align="center" wrap="nowrap">
            {hasSecondary && (
              <Button
                variant={styles.secondaryButtonVariant}
                size="sm"
                onClick={onSecondary}
                aria-label={secondaryAriaLabel}
              >
                {secondaryText}
              </Button>
            )}
            {hasConfirm && (
              <Button
                variant={styles.confirmButtonVariant}
                color={styles.confirmButtonColor}
                size="sm"
                onClick={onConfirm}
                aria-label={confirmAriaLabel}
              >
                {confirmText}
              </Button>
            )}
            {rightSection}
          </Group>
        )}
      </Group>
    </Notification>
  );
};
