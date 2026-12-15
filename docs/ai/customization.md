---
title: AI customization
summary: "Change how Metabot appears in Metabase for a branded look."
---

# AI customization

{% include plans-blockquote.html feature="AI customization" %}

_Admin > AI > Customization_

To navigate to the AI customization settings:

1. Click the **grid** icon in the upper right.
2. Click **Admin**.
3. Go to the **AI** tab.
4. Click on the **Customization** tab.

These customizations are just surface-level. If you want to change the AI's behavior, check out [System prompts](./system-prompts.md).

## Metabot's name

Rename Metabot. The new name shows up everywhere Metabase refers to Metabot (sidebar, buttons, suggested prompts, empty states).

## Metabot's icon

Upload a custom icon. SVG or PNG with a transparent background gives the cleanest result. Max size is 1MB.

## Show Metabot illustrations

![Metabot illustrations](https://cdn.metabase.com/docs/705a20735dd798c99a396168fc221b49645d7ba8bb0894af57d15e7667f6763a/metabot-illustrations.png?w=922&h=650)

This toggle controls whether the default decorative illustrations show in the Metabot chat sidebar.

## Customize Metabot with environment variables

On self-hosted Metabases, you can also customize Metabot with [environment variables](../configuring-metabase/environment-variables.md) or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

| Setting                                                   | Environment variable                                                                                              |
| --------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| [Metabot's name](#metabots-name)                          | [`MB_METABOT_NAME`](../configuring-metabase/environment-variables.md#mb_metabot_name)                             |
| [Show Metabot illustrations](#show-metabot-illustrations) | [`MB_METABOT_SHOW_ILLUSTRATIONS`](../configuring-metabase/environment-variables.md#mb_metabot_show_illustrations) |

## Further reading

- [AI settings](./settings.md)
- [AI usage controls](./usage-controls.md)
- [AI system prompts](./system-prompts.md)
- [Metabot](./metabot.md)
