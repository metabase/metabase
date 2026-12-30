import { action } from "@storybook/addon-actions";

import { UpsellCta } from "./UpsellCta";

export default {
  title: "Patterns/Upsells/UpsellCta",
  component: UpsellCta,
};

export const CtaButton = () => (
  <UpsellCta
    upsellAction={{ kind: "callback", onClick: action("clicked") }}
    buttonText="Try it now"
    onClickCapture={() => {}}
  />
);

export const CtaButtonLarge = () => (
  <UpsellCta
    upsellAction={{ kind: "callback", onClick: action("clicked") }}
    buttonText="Try it now"
    onClickCapture={() => {}}
    size="large"
  />
);

export const CtaExternalLink = () => (
  <UpsellCta
    upsellAction={{ kind: "externalLink", url: "https://store.metabase.com" }}
    buttonText="Try it now"
    onClickCapture={() => {}}
  />
);

export const CtaInternalLink = () => (
  <UpsellCta
    upsellAction={{ kind: "internalLink", to: "/admin/settings/embed" }}
    buttonText="Try it now"
    onClickCapture={() => {}}
  />
);
