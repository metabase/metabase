import { Card, type CardProps } from "@mantine/core";
import type { ReactNode } from "react";

import type { IconName } from "metabase-types/api/icon";

import type { ColorName } from "../../../colors/types";
import { Icon } from "../../icons";
import { Center } from "../../layout/Center";
import { Group } from "../../layout/Group";
import { SimpleGrid } from "../../layout/SimpleGrid";
import { Stack } from "../../layout/Stack";
import { Text } from "../../typography/Text";
import { Box } from "../../utils/Box";

import { CardHeader, type CardHeaderProps } from "./CardHeader";

export type AttributeCardStatus =
  | "positive"
  | "warning"
  | "negative"
  | "neutral";

const STATUS_COLORS = {
  positive: "feedback-positive",
  warning: "feedback-warning",
  negative: "feedback-negative",
  neutral: "feedback-neutral-strong",
} satisfies Record<AttributeCardStatus, ColorName>;

export type AttributeCardAttribute = {
  /** The attribute's value, in bold. */
  value: ReactNode;
  /** What the value is, under it in secondary text. */
  label?: ReactNode;
} & (
  | { icon: IconName; status?: never }
  | {
      /** Shows a colored dot in the circle instead of an icon. */
      status: AttributeCardStatus;
      icon?: never;
    }
);

export type AttributeCardProps = Omit<CardProps, "title" | "children"> &
  CardHeaderProps & {
    attributes: AttributeCardAttribute[];
  };

/**
 * A card with a heading, optional supporting text, and a two-column grid of
 * read-only attributes, each with an icon or a status dot in a circle.
 */
export function AttributeCard({
  title,
  description,
  meta,
  attributes,
  ...cardProps
}: AttributeCardProps) {
  return (
    <Card variant="outlined" {...cardProps}>
      <Stack gap="lg">
        <CardHeader title={title} description={description} meta={meta} />
        <SimpleGrid cols={2} spacing="lg" verticalSpacing="xl">
          {attributes.map((attribute, index) => (
            <Group key={index} gap="md" wrap="nowrap" align="center">
              <Center
                w="2.5rem"
                h="2.5rem"
                bg="background_surface-secondary"
                style={{ borderRadius: "50%", flexShrink: 0 }}
              >
                {attribute.status != null ? (
                  <Box
                    w="0.625rem"
                    h="0.625rem"
                    bg={STATUS_COLORS[attribute.status]}
                    style={{ borderRadius: "50%" }}
                  />
                ) : (
                  <Icon name={attribute.icon} c="icon-secondary" />
                )}
              </Center>
              <Stack gap="xxs" miw={0}>
                <Text fw="bold" truncate>
                  {attribute.value}
                </Text>
                {attribute.label != null && (
                  <Text size="sm" c="text-secondary" truncate>
                    {attribute.label}
                  </Text>
                )}
              </Stack>
            </Group>
          ))}
        </SimpleGrid>
      </Stack>
    </Card>
  );
}
