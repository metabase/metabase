import cx from "classnames";
import { useMount } from "react-use";
import { t } from "ttag";

import {
  Box,
  Flex,
  Icon,
  Stack,
  Text,
  Title,
  UnstyledButton,
} from "metabase/ui";

import S from "./UpsellBanner.module.css";
import {
  type DismissibleProps,
  UpsellWrapperDismissible,
} from "./UpsellBannerDismissible";
import { type UpsellAction, UpsellCta } from "./UpsellCta";
import { UpsellGem } from "./UpsellGem";
import { UpsellWrapper } from "./UpsellWrapper";
import { trackUpsellClicked, trackUpsellViewed } from "./analytics";

type UpsellBannerPropsBase = {
  title: string;
  buttonText: string;
  campaign: string;
  location: string;
  large?: boolean;
  children?: React.ReactNode;
  style?: React.CSSProperties;
  upsellAction: UpsellAction;
};

export type UpsellBannerProps =
  | UpsellBannerPropsBase
  | (UpsellBannerPropsBase & DismissibleProps);

export const UpsellBannerInner: React.FC<UpsellBannerProps> = ({
  title,
  buttonText,
  upsellAction,
  campaign,
  location,
  large,
  children,
  ...props
}: UpsellBannerProps) => {
  useMount(() => {
    trackUpsellViewed({ location, campaign });
  });

  const { dismissible, onDismiss, ...domProps } =
    "dismissible" in props
      ? props
      : { dismissible: false, onDismiss: () => {} };
  const gemSize = large ? 24 : undefined;
  // Without body text there is only the single title line, so top-aligning the
  // row would leave the gem and the button sitting above it.
  const hasBody = Boolean(children);

  return (
    <Box
      className={cx(S.UpsellBannerComponent, large && hasBody && S.Large)}
      data-testid="upsell-banner"
      bg="background_page-primary"
      {...domProps}
    >
      <Flex align={hasBody ? "flex-start" : "center"} gap="sm" wrap="nowrap">
        <UpsellGem size={gemSize} mt={hasBody ? "1px" : undefined} />

        <Stack gap="xxs">
          <Title lh={1.25} order={3} size="md">
            {title}
          </Title>
          {children && (
            <Text lh="1rem" size="sm" c="text-secondary">
              {children}
            </Text>
          )}
        </Stack>
      </Flex>

      <Flex align="center" gap="lg">
        <UpsellCta
          upsellAction={upsellAction}
          buttonText={buttonText}
          onClickCapture={() => trackUpsellClicked({ location, campaign })}
          size={large ? "large" : undefined}
        />

        {dismissible && (
          <UnstyledButton
            role="button"
            component={Icon}
            size="1rem"
            name="close"
            aria-label={t`Dismiss banner`}
            onClick={onDismiss}
          />
        )}
      </Flex>
    </Box>
  );
};

export const UpsellBanner = UpsellWrapperDismissible(
  UpsellWrapper(UpsellBannerInner),
);
