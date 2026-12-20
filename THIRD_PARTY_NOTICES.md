# License notices

HyperIsland is distributed as a combined work under the [GNU General Public License, version 3](LICENSE). The [MIT copyright and permission notice](LICENSE-MIT) applies to HyperIsland code previously distributed under MIT.

## HyperTweak three-island implementation

The code under `android/app/src/main/kotlin/io/github/hyperisland/xposed/hook/SystemUI/behavior/threeisland/` incorporates GPLv3 code by TakeKazeX and HyperTweak contributors. [HyperTweak source at commit a5eaeef65bf85b6be8956503be787b240edd44d6](https://github.com/TakeKazeX/HyperTweak/tree/a5eaeef65bf85b6be8956503be787b240edd44d6/app/src/main/kotlin/com/takekazex/hypertweak/hook/rules/systemui/island).

HyperIsland modified this code on 2026-12-05 to use its plugin loader, configuration, hook lifecycle and material handling. The port enables three-island scheduling with native circular side slots.

## QingHui（轻回）

The code under `android/app/src/main/java/io/github/hyperisland/quickreply/` and
`android/app/src/main/kotlin/io/github/hyperisland/quickreply/` incorporates GPLv3 code from
[QingHui](https://github.com/huiyuanhenzhuai/QingHui) by huiyuanhenzhuai and contributors.

HyperIsland modified this code on 2026-12-20: the source was relocated to the
`io.github.hyperisland.quickreply` package, made per-app configurable through
`QuickReplyPolicy`, restricted to the `com.android.systemui` scope, and wired into
HyperIsland's settings, config routing and hook lifecycle. The port keeps the original
quick-reply button, freeform-window sizing and send-click logic.

## HyperSpectrum

See the [HyperSpectrum notice](android/app/src/main/assets/HyperSpectrum-NOTICE.txt) and [Apache License 2.0](android/app/src/main/assets/HyperSpectrum-LICENSE.txt).
