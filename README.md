> [!NOTE]
> This is the Topixity fork of [Canvas](https://github.com/CraftCanvasMC/Canvas), made for our own servers. Please don't report issues of this fork to Canvas.
>
> `main` is the only branch we work on. It is based on Canvas for Minecraft 26.3.
>
> **What it adds**
> - `Server#createWorldAsync(WorldCreator)`: creates or loads a world while the server is running. The files are read and the level is constructed on another thread, the global region only registers the world and calls the events. The returned future completes on the global region.
> - Unloading a world (`Server#unloadWorldAsync`) waits for its regions, saves and closes the files on another thread. A failure in there no longer stops the server, `save = false` is respected, `WorldUnloadEvent` is called, and players who are teleporting into the world are brought back.
> - Less memory and CPU use with the same API and the same game, see below.
> - Fixes for more than 30 bugs, among them lost and duplicated items, lost player and chunk data, and crashes of the whole server. Each commit describes what it changes.
>
> The async worlds are in the *Async world creation and unloading* feature patches and in `io.canvasmc.canvas.threadedregions.world`.
>
> **Memory and CPU**
>
> Measured against the same Canvas with only the async worlds, with bots and without plugins (the locator bar was off for it, with it it does not get past 2 TPS with 200 players in one place):
>
> | | before | after |
> |---|---|---|
> | tick, 300 players in one place | 39 ms | 18 ms |
> | tick, 500 players in one place | 81 ms (only 411 of them got in) | 29 ms |
> | tick, 300 players who fight in one place | 45 ms | 22 ms |
> | network threads, per packet sent | not measured | 0.29 µs |
> | live heap, 300 scattered players | 5.7 GB | 1.8 GB |
> | CPU, 300 scattered players | 6.4 cores | 4.0 cores |
> | smallest heap for 300 scattered players, ZGC | 8 GB | 4 GB |
> | generating 92,450 chunks | 312 s | 169 s |
> | loading 92,450 chunks from the disk | 36 s | 15 s |
>
> The behaviour of the game stays the same: 30 scenes with fights, every kind of mob, vehicles, displays, items, redstone, menus, growth, spawning, portals and moving regions were played tick by tick on the old and the new build, and every entity, block, packet, event and random number was compared. Known differences from Canvas: groups of mobs can walk out of the chunk they spawn in, as in vanilla, and the positions on the locator bar are looked at once per tick instead of on every move.
>
> Some of the fixes come from other people and are used under the GPLv3: fourteen commits of [Paper](https://github.com/PaperMC/Paper) by Nassim Jahnke, David, KioProject, Bjarne Koll and eastmadc, and changes from open pull requests of Canvas by Bekston (376), PluginsKers (383), semianarchymc (391) and MioArchive (397). Two more changes are based on the pull requests 360 and 361 by VertCode.
>
> Recommended: Java 25 with `-XX:+UseCompactObjectHeaders`, and `threaded-regions.grid-exponent: 3` in `paper-global.yml` when the players are spread over many places. With ZGC, `-XX:ZUncommitDelay=60 -XX:ZCollectionInterval=60` gives memory back to the system when it is not used.
>
> These parts can be switched off one by one if something looks wrong:
>
> | switch | what it turns off |
> |---|---|
> | `chunk-system.compress-unused-chunk-data: false` in the Canvas config | keeping blocks and light that are not in use packed in memory |
> | `-Dcanvas.disablePacketLog=true` | storing the packets of a crowd once per region instead of once per player |
> | `-Dcanvas.disableFramePath=true` | writing small packets without the handlers of the pipeline |
> | `-Dcanvas.disableSharedChunkPackets=true` | sending the same chunk packet to several players |
> | `-Dcanvas.disableComponentTags=true` | encoding texts without codecs |
> | `-Dcanvas.packetCompressionCacheMb=0` | compressing a packet for many players only once |
> | `-Dcanvas.disableNativeRegionCompression=true` | compressing region files with libdeflate |
> | `-Dcanvas.trimNativeHeap=false` | giving free native memory back to the system |
> | `-Dio.netty.noUnsafe=true` | fast network buffers |
> | `taskCoalesceMillis: 0` in the Canvas config | running tasks together that arrive shortly after each other |

![title](./canvas_title.png)

[![License: GPL-3.0](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)  
[![GitHub stars](https://img.shields.io/github/stars/CraftCanvasMC/Canvas)](https://github.com/CraftCanvasMC/Canvas)  
[![GitHub forks](https://img.shields.io/github/forks/CraftCanvasMC/Canvas)](https://github.com/CraftCanvasMC/Canvas)  

CanvasMC is a fork of Folia introducing numerous fixes to region threading to improve stability, whilst also adding
various performance enhancements to the dedicated server

---
[![bStats Graph Data](https://bstats.org/signatures/server-implementation/Canvas.svg)](https://bstats.org/plugin/server-implementation/Canvas)
---

## Why Canvas?

- ### Improved server stability
  - SpottedLeaf authored Folia, and his code is no doubt absolutely incredible, however there are still a lot of
    unresolved bugs and issues still in Folia. Canvas comes packaged with over **80** fixes to region threading to try
    and fix these issues, and has plans to upstream its patches to Folia. At the time of writing, some of these patches
    are already in the process of being upstreamed in open PRs.
- ### Numerous optimizations
  - Canvas is not only focused on trying to complete and stabilize region threading. Canvas also comes with numerous
    performance enhancements to help ensure your server not only is stable, but also smooth and fast at high player
    counts
- ### Extensive configuration
  - Canvas has a wide array of customization and performance options you can tweak to your liking. The default
    configurations provided by Canvas are aimed for **Vanilla compatibility first** and performance **second.**
- ### Faster updates
  - While Canvas is a fork of Folia, Canvas upstreams from Paper, meaning we can update the region threading patch on
    our own without having to rely on Folia for an update first. This allows us to even update to newer Minecraft
    versions before Folia even starts updating
- ### Spark region profiling
  - Canvas includes a modified version of the Spark profiler allowing you to profile specific regions rather than the
    whole server with Spark, replacing the Folia profiler provided in LeafPile.
- ### Knowledgeable team
  - Our development team is comprised of skilled developers, dedicating hundreds of hours of our personal time and
    effort working on Canvas and other projects under our organization

## What does Canvas upstream from?

Canvas is a bit of an odd fork in the sense of where we upstream from. Yes, technically we are a Folia fork, given our
patches are infact based on Folia. However, we bundle the Folia patches in our own repository, allowing us to upstream
from **Paper**, making us sort of a mix of a Folia fork and a Paper fork. We are unsure which one we technically would
classify as, so we just call ourselves a Folia fork since that's just easier to understand.

---

## Getting Started

### Downloading & Running

1. Download the latest server JAR from the **Downloads** page on [canvasmc.io](https://canvasmc.io/downloads/canvas).  
2. Launch using Java (Java 25+ required) with your preferred arguments and configuration.

### Building from Source

**Requirements:**

- Java 25
- Git (configured with name/email)

**Common build commands:**

```bash
./gradlew applyAllPatches # Applies all patches to construct the Canvas source
./gradlew createPaperclipJar # Creates the paperclip jar
./gradlew runDevServer # Starts a development server locally
```

## Documentation & Resources

* **Official Documentation**: [https://docs.canvasmc.io](https://docs.canvasmc.io)
* **Community & Support**: Join the Canvas [Discord](https://canvasmc.io/discord)
* **Issue Tracker / Contributing**: Use this GitHub repo for reporting bugs, proposing features, and submitting
                                    pull requests

---

## Contributing

We welcome many forms of contributions:

* Code (bug fixes, features)
* Documentation improvements
* Testing & bug reporting
* Community help & support
* Donations to help support the developers

See the [Canvas Contributing Guide](https://docs.canvasmc.io/canvas/developers/contributing/canvas/) for more detail.

---

## Compatibility & Notes

* Canvas is a fork of **Folia** and is *not* a drop-in replacement for Purpur, Paper, or other non-Folia forks. It's
  intended primarily for environments already using Folia or Folia-based forks. If you need help migrating from Folia or
  from other non-Folia forks, please reach out in our discord and we will be happy to help
* The project adheres strictly to Folia’s threading and safety rules and does *not* permit bypassing them. While yes,
  this is the bare minimum, we say this as to showcase our intent for wanting to try not to permit potentially unsafe
  actions being executed in the server, say via a plugin not marked as supporting Folia for example. If you require
  this for your own use, you are advised to please search for another fork of Folia or fork the repository yourself and
  make the necessary changes you require

---

## Licenses and Acknowledgements

Canvas' license inherits from its upstream project sources. As such, Canvas is licensed under [GNU General Public
License V3](https://github.com/CraftCanvasMC/Canvas/blob/main/LICENSE) along with the patches authored by the CanvasMC
team unless stated otherwise within the patch itself.

Canvas incorporates patches inspired by or derived from other Minecraft projects (e.g. **Lithium**, **Leaf**,
**Luminol**, etc) alongside our own patch sets. Canvas includes a full set of licenses from these sources available in
the `/canvas-server/src/main/resources/META-INF/licenses/` directory of our repository.

Canvas is also dedicated to trying to showcase our contributors in our software. From a "Contributor" role on our
Discord to being mentioned by name inside our own software in our version command, we at CanvasMC are always trying to
make an effort to showcase our community and contributors since frankly, Canvas would not be what it is without them.

---

## Donating

You can donate to support Canvas' work by donating [here](https://ko-fi.com/dueris)
