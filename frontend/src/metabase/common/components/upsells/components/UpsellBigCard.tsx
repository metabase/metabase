import { useMount } from "react-use";

import { Box, Flex, Image, Stack, Text, Title } from "metabase/ui";

import S from "./UpsellBigCard.module.css";
import { type UpsellAction, UpsellCta } from "./UpsellCta";
import { UpsellGem } from "./UpsellGem";
import { UpsellWrapper } from "./UpsellWrapper";
import { trackUpsellClicked, trackUpsellViewed } from "./analytics";

export type UpsellBigCardProps = React.PropsWithChildren<{
  title: string;
  buttonText: string;
  campaign: string;
  location: string;
  illustrationSrc?: string;
  style?: React.CSSProperties;
  upsellAction: UpsellAction;
}>;

export const UpsellBigCardInner: React.FC<UpsellBigCardProps> = ({
  title,
  buttonText,
  upsellAction,
  campaign,
  illustrationSrc,
  location,
  children,
  ...props
}: UpsellBigCardProps) => {
  useMount(() => {
    trackUpsellViewed({ location, campaign });
  });

  return (
    <Box
      data-testid="upsell-big-card"
      className={S.UpsellBigCardComponent}
      bg="background_page-primary"
      {...props}
    >
      <Flex px="xxl" py="lg">
        <UpsellGem size={24} />
        <Stack align="flex-start" gap={0} ml="0.75rem" maw="18.75rem">
          <Title order={2} lh={1} mb="sm" pr="1rem">
            {title}
          </Title>
          <Text lh="xl" mb="xl">
            {children}
          </Text>
          <UpsellCta
            upsellAction={upsellAction}
            buttonText={buttonText}
            onClickCapture={() => trackUpsellClicked({ location, campaign })}
            size="large"
          />
        </Stack>
      </Flex>
      {illustrationSrc && (
        <Image src={illustrationSrc} p="lg" pl={0} w="auto" />
      )}
    </Box>
  );
};

export const UpsellBigCard = UpsellWrapper(UpsellBigCardInner);
