# Upsells Components

The components in the `components/` directory here have been carefully designed, and should not be customized beyond the options they expose. If you are trying to further customize the appearance or behavior of these components, please talk with a designer about adjusting the design system.

## Usage Rules

1. All upsell components and implementations should live in this directory, nowhere else.
2. All upsell implementations should be built using the design system components in the `components/` directory.
3. All exported components in the `components/` should have storybook stories.
4. All exports from the `components/` directory should be wrapped in the UpsellWrapper HoC to ensure that the upsell is displayed only to the correct users.
5. All exports from the `components/` directory should use `trackUpsellViewed` and `trackUpsellClicked` to track views and clicks.
6. Build upsell links in the caller, not in the base components: `PLUGIN_ADMIN_SETTINGS.useUpsellFlow({ campaign, location })` for upgrade CTAs, `useStoreUrl(path, withUtmParams({ campaign, location }))` for store links. Both add the anonymous tracking params.
7. Spread the `useUpsellFlow` result into the component (or pass its `url` and `onClick`) and don't override `onClick`. It picks the behaviour: Cloud opens the upgrade modal, an unlicensed self-hosted EE build opens the Store checkout tab that activates the bought license, and everything else links to the Store's `/upgrade`, which picks the www upgrade page by `location`. Pass `feature` with the token feature the upsell sells.
8. The Store checkout sells only the Pro self-hosted plan. If an upsell promotes something Pro self-hosted doesn't include (an Enterprise-only feature, an add-on, a cloud-only feature), call `useDefaultUpsellFlow` instead so unlicensed self-hosted instances get the upgrade page, and add the location to mb-store `src/pages/upgrade.tsx` `UPGRADE_PATHS` if it needs its own landing page.
