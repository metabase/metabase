import { Card, type CardProps } from "@mantine/core";
import type { ReactNode } from "react";

import { Button, type ButtonProps } from "../../buttons/Button";
import { Group } from "../../layout/Group";
import { Stack } from "../../layout/Stack";
import { Text } from "../../typography/Text";

import { CardHeader, type CardHeaderProps } from "./CardHeader";

/** Props of a card button; `children` is its label. The card sets the variant. */
export type BasicCardAction = Omit<ButtonProps, "variant">;

export type BasicCardProps = Omit<CardProps, "title" | "children"> &
  CardHeaderProps & {
    /** Body paragraphs. A string renders as one paragraph. */
    children?: ReactNode;
    primaryAction?: BasicCardAction;
    secondaryAction?: BasicCardAction;
  };

/**
 * A card with a heading, optional supporting text, body paragraphs and up to
 * two buttons in the bottom-left corner.
 */
export function BasicCard({
  title,
  description,
  meta,
  children,
  primaryAction,
  secondaryAction,
  ...cardProps
}: BasicCardProps) {
  return (
    <Card variant="outlined" {...cardProps}>
      <Stack gap="md">
        <CardHeader title={title} description={description} meta={meta} />
        {children != null && (
          <Stack gap="sm">
            {typeof children === "string" ? <Text>{children}</Text> : children}
          </Stack>
        )}
        {(primaryAction || secondaryAction) && (
          <Group gap="sm" mt="sm">
            {primaryAction && <Button {...primaryAction} variant="filled" />}
            {secondaryAction && (
              <Button {...secondaryAction} variant="default" />
            )}
          </Group>
        )}
      </Stack>
    </Card>
  );
}
