## Summary

<!-- Briefly describe what this pull request changes and why. -->

## Modules Affected

- [ ] `:app`
- [ ] `:core:engine-api`
- [ ] `:core:security`
- [ ] `:core:engine-media`
- [ ] `:core:engine-database`
- [ ] `:core:engine-document`
- [ ] `:features:office`
- [ ] `:features:cadvector`
- [ ] `:features:archives`
- [ ] `:features:gpl-engines`
- [ ] Docs / Build / Scripts

## Verification

- [ ] Unit tests pass locally across all 10 modules and both `:app` flavors (`./gradlew testDebugUnitTest :app:testGooglePlayDebugUnitTest :app:testStandaloneDebugUnitTest`)
- [ ] No third-party GPL/LGPL/MPL code was added to non-GPL modules (`:core:engine-api`, `:core:security`, `:core:engine-media`, `:core:engine-database`, `:core:engine-document` excluding `svg/*.kt`, `:features:office`, `:features:archives`, `:features:cadvector`)

## Contributor License Agreement (Required)

- [ ] I have read and agree to the [FullFileStudio Individual Contributor License Agreement (CLA)](../CLA.md), and I confirm that I have the right to grant the copyright and patent licenses specified therein (including dual licensing under `GPL-3.0-or-later` and alternative licenses per [LICENSING.md](../LICENSING.md)).
