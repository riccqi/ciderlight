#!/bin/zsh
# Compares this checkout against a baseline build of Ciderlight, in game: the check for a Minecraft version upgrade.
#
# Every scene is built by the benchmark harness (Benchmark.java) in a fresh superflat world, once on each build, from
# the same camera, and screenshotted. The shots are diffed pixel by pixel: scenes over the threshold are listed in
# the report, to look at their side-by-side image (baseline | this checkout | difference x4). Animated things
# (water waves, swaying leaves, glint, particles, lightning, random player skins) always differ a little.
# Scenes named plain_* run with Ciderlight's shaders off and are also compared with vanilla's own renderer. Every game
# log is scanned for shader rejections, exceptions and Metal validation errors.
#
#   tools/compare-versions.sh                       the core scenes against main, and one benchmark round (~10 min)
#   tools/compare-versions.sh --all --perf 3        every scene and 3 benchmark rounds (~35 min): for a big upgrade
#   tools/compare-versions.sh --baseline v0.1.17    against a tag or any other ref
#   tools/compare-versions.sh zoo water             only these scenes (list them with --list)
#   tools/compare-versions.sh --perf 0              no benchmark (--perf N: N alternating rounds of each build, and vanilla)
#   tools/compare-versions.sh --validate            also run zoo and oit under Metal API validation (this checkout)
#
# The baseline is checked out with `git worktree` (kept between runs, in $CIDERLIGHT_BASELINE_DIR or a temporary
# folder) and must still run its own Minecraft version: a release build of the old version. Results land in
# build/compare/ (report.txt, <scene>-<build>.png, <scene>-cmp.png, logs). Each scene opens a game window for about
# 40 seconds. Leave the machine alone meanwhile: other apps drawing compete for the
# GPU. Benchmark numbers depend on the display the window opens on (vanilla's Vulkan renderer is held to the built-in
# 120 Hz panel, not to an external one), so only compare numbers from the same run.
set -u
setopt null_glob

ROOT=${0:A:h:h}
BASELINE=main
PERF=1
VALIDATE=0
THRESHOLD=2.0
OUT=$ROOT/build/compare
BASE_DIR=${CIDERLIGHT_BASELINE_DIR:-${${TMPDIR:-/tmp}%/}/ciderlight-baseline}
picked=()
while (( $# )); do
  case $1 in
    --baseline) BASELINE=$2; shift 2 ;;
    --baseline-dir) BASE_DIR=$2; shift 2 ;;
    --out) OUT=${2:A}; shift 2 ;;
    --perf) PERF=$2; shift 2 ;;
    --validate) VALIDATE=1; shift ;;
    --threshold) THRESHOLD=$2; shift 2 ;;
    --list) LIST=1; shift ;;
    --all) EVERY=1; shift ;;
    -h|--help) sed -n '2,/^set -u/p' $0 | grep '^#' | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) picked+=$1; shift ;;
  esac
done

# Java: JAVA_HOME, else the runtime the Minecraft launcher installs (Java 25).
if [[ -z ${JAVA_HOME:-} ]]; then
  JAVA_HOME=$(ls -d ~/Library/Application\ Support/minecraft/runtime/java-runtime-*/mac-os-arm64/java-runtime-*/jre.bundle/Contents/Home 2>/dev/null | sort | tail -1)
fi
[[ -x $JAVA_HOME/bin/java ]] || { echo "Set JAVA_HOME to a Java 25 JDK" >&2; exit 1; }
export JAVA_HOME

# ---- scenes ----

# A zoo in front of the scene camera (it looks south from 5000 214 4978): mobs with armour and glint, dropped items,
# display entities, block entities and a beacon beam. Runs as -Dciderlight.benchThen, at the player.
zoo() {
  local z="0.5:difficulty easy" c
  for c in \
    "summon spider 4998 201 4997 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f]}" \
    "summon enderman 5001 201 4998 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f]}" \
    "summon zombie 5004 201 4997 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f],equipment:{head:{id:'minecraft:diamond_helmet',count:1,components:{'minecraft:enchantment_glint_override':true}},chest:{id:'minecraft:diamond_chestplate',count:1},legs:{id:'minecraft:iron_leggings',count:1},feet:{id:'minecraft:leather_boots',count:1},mainhand:{id:'minecraft:iron_sword',count:1}}}" \
    "summon skeleton 5007 201 4998 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f],equipment:{head:{id:'minecraft:golden_helmet',count:1},mainhand:{id:'minecraft:bow',count:1}}}" \
    "summon item 4999 202 4995 {NoGravity:1b,PickupDelay:32767,Age:-32768,Item:{id:'minecraft:diamond_sword',count:1,components:{'minecraft:enchantment_glint_override':true}}}" \
    "summon item 5001 202 4995 {NoGravity:1b,PickupDelay:32767,Age:-32768,Item:{id:'minecraft:grass_block',count:1}}" \
    "summon end_crystal 5006 202 5001 {ShowBottom:1b}" \
    "summon text_display 5000 206 4997 {text:'Ciderlight',billboard:'center'}" \
    "summon block_display 4995 201 4996 {block_state:{Name:'minecraft:redstone_lamp',Properties:{lit:'true'}}}" \
    "setblock 4996 201 4999 chest[facing=north]" \
    "setblock 4995 201 4999 oak_sign[rotation=8]{front_text:{messages:['Ciderlight','sign text','','']}}" \
    "setblock 4994 201 4999 red_banner[rotation=8]{patterns:[{color:'white',pattern:'minecraft:cross'}]}" \
    "setblock 4993 201 5000 enchanting_table" \
    "setblock 4997 201 5002 purple_shulker_box" \
    "setblock 4999 201 5002 player_head" \
    "setblock 5001 201 5002 decorated_pot" \
    "setblock 5008 201 5000 campfire" \
    "fill 4989 200 4999 4991 200 5001 iron_block" \
    "setblock 4990 201 5000 beacon"; do z="$z|1:$c"; done
  print -r -- $z
}
# A small Nether scene above the roof: lava, fire, soul fire, glowstone, a portal, a fungus and mobs.
nether() {
  local n="1:execute in minecraft:the_nether run tp @s 5000 140 5000 0 30|1.5:difficulty easy" c
  for c in "fill ~-10 ~-6 ~2 ~10 ~-6 ~24 netherrack" "fill ~-4 ~-6 ~8 ~4 ~-6 ~14 lava" "setblock ~-8 ~-6 ~6 soul_sand" "setblock ~-8 ~-5 ~6 soul_fire" \
    "setblock ~-6 ~-6 ~6 netherrack" "setblock ~-6 ~-5 ~6 fire" "fill ~6 ~-5 ~10 ~6 ~-4 ~10 glowstone" "fill ~-2 ~-5 ~18 ~1 ~-1 ~18 obsidian" \
    "fill ~-1 ~-4 ~18 ~0 ~-2 ~18 nether_portal[axis=x]" "setblock ~5 ~-6 ~16 crimson_nylium" "setblock ~5 ~-5 ~16 crimson_fungus" \
    "summon blaze ~-4 ~-5 ~16 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f]}" "summon piglin ~3 ~-5 ~14 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f]}" \
    "summon magma_cube ~7 ~-5 ~13 {NoAI:1b,PersistenceRequired:1b,Size:2}"; do n="$n|4:$c"; done
  print -r -- $n
}
# A small End scene: end sky, portal, gateway beam, frames, an end rod, chorus and mobs.
the_end() {
  local e="1:execute in minecraft:the_end run tp @s 5000 150 5000 0 30|1.5:difficulty easy" c
  for c in "fill ~-10 ~-6 ~2 ~10 ~-6 ~24 end_stone" "fill ~-3 ~-5 ~10 ~-3 ~-2 ~10 purpur_pillar" "setblock ~3 ~-5 ~10 end_rod" "setblock ~4 ~-5 ~12 chorus_flower" \
    "setblock ~0 ~-5 ~18 end_gateway" "setblock ~-6 ~-5 ~14 end_portal_frame[eye=true]" "fill ~-2 ~-6 ~6 ~2 ~-6 ~7 end_portal" \
    "summon enderman ~-4 ~-5 ~16 {NoAI:1b,PersistenceRequired:1b,Rotation:[180f,0f]}" "summon shulker ~6 ~-5 ~16 {NoAI:1b,PersistenceRequired:1b}"; do e="$e|4:$c"; done
  print -r -- $e
}

ALL=(base zoo zoo_night sunset thunder water glass fog foliage inventory hand third break nether end plain_zoo plain_water plain_nether oit)
# The default: terrain and shadows, entities and block entities, water, the creative inventory's icons, the Nether, shaders off
# against vanilla, and improved transparency. The rest cover things these rarely miss alone (sky colours, weather, items in hand).
CORE=(base zoo water inventory nether plain_zoo oit)
if (( ${+LIST} )); then print -l $ALL; exit 0; fi
# Sets `args` (Gradle -P options) and `scene_opts` (lines to set in options.txt) for a scene.
scene() {
  scene_opts=()
  case $1 in
    base) args=() ;;
    zoo) args=("-PbenchThen=$(zoo)") ;;
    zoo_night) args=("-PbenchThen=$(zoo)" -PbenchTime=18000) ;;
    sunset) args=(-PbenchTime=12700 -PbenchYaw=90 -PbenchPitch=2) ;;
    thunder) args=(-PbenchWeather=thunder -PbenchLightning=true) ;;
    water) args=(-PbenchWater=true -PbenchReflection=true) ;;
    glass) args=(-PbenchGlass=true) ;;
    fog) args=(-PbenchFog=true) ;;
    foliage) args=(-PbenchFoliage=true -PbenchTrees=true) ;;
    inventory) args=("-PbenchThen=0.5:gamemode creative @s|1:give @s minecraft:torch 16" -PbenchInventory=functional_blocks) ;;
    hand) args=("-PbenchThen=0.5:gamemode creative @s" "-PbenchItem=minecraft:diamond_sword[minecraft:enchantment_glint_override=true]") ;;
    third) args=("-PbenchThen=0.5:gamemode creative @s" -PbenchThirdPerson=true -PbenchItem=minecraft:shield) ;;
    break) args=(-PbenchBreak=true) ;;
    nether) args=("-PbenchThen=$(nether)") ;;
    end) args=("-PbenchThen=$(the_end)") ;;
    plain_zoo) args=(-Pnoshaders "-PbenchThen=$(zoo)") ;;
    plain_water) args=(-Pnoshaders -PbenchWater=true "-PbenchThen=$(zoo)") ;;
    plain_nether) args=(-Pnoshaders "-PbenchThen=$(nether)") ;;
    # Order-independent transparency (Improved Transparency), which only runs with Ciderlight's shaders off.
    oit) args=(-Pnoshaders -PbenchGlass=true "-PbenchThen=$(zoo)"); scene_opts=(improvedTransparency:true) ;;
    *) echo "unknown scene $1 (see --list)" >&2; exit 2 ;;
  esac
}

# ---- builds ----

mkdir -p $OUT
REPORT=$OUT/report.txt
: > $REPORT
log() { print -r -- "$*" | tee -a $REPORT; }

if [[ ! -d $BASE_DIR/.git && ! -f $BASE_DIR/.git ]]; then
  git -C $ROOT worktree prune # forget a baseline whose temporary folder was cleaned up
  git -C $ROOT worktree add --detach $BASE_DIR $BASELINE >/dev/null 2>&1 || { echo "cannot check out $BASELINE at $BASE_DIR" >&2; exit 1; }
else
  git -C $BASE_DIR checkout --detach -q $BASELINE || exit 1
fi
log "baseline: $BASELINE ($(git -C $BASE_DIR log -1 --format='%h %s')) at $BASE_DIR"
log "current:  $(git -C $ROOT log -1 --format='%h %s')$(git -C $ROOT diff --quiet HEAD || echo ' + uncommitted changes')"
for d in $BASE_DIR $ROOT; do
  log "  $(grep -E '^minecraft_version=' $d/gradle.properties)  (${d:t})"
done

IMGDIFF=$OUT/imgdiff
clang -fobjc-arc -O2 -framework Foundation -framework CoreGraphics -framework ImageIO $ROOT/tools/imgdiff.m -o $IMGDIFF || exit 1

# Settings every run uses (the README's benchmark settings), merged into each checkout's run/options.txt; the first
# line also skips the first-run accessibility screen, which would stop the harness before the title screen.
BENCH_OPTIONS=(onboardAccessibility:false enableVsync:false maxFps:260 renderDistance:16 simulationDistance:12 fullscreen:false
  pauseOnLostFocus:false joinedFirstServer:true tutorialStep:none improvedTransparency:false)
set_options() { # dir key:value...
  local file=$1/run/options.txt kv; shift
  mkdir -p ${file:h}; touch $file
  for kv in "$@"; do
    grep -v "^${kv%%:*}:" $file > $file.tmp; print -r -- $kv >> $file.tmp; mv $file.tmp $file
  done
}
for d in $BASE_DIR $ROOT; do set_options $d $BENCH_OPTIONS; done

GRADLE=("-Porg.gradle.java.installations.paths=$JAVA_HOME" -PbenchFlatWorld=bench -PbenchScene --console=plain)
# Runs the game once in a fresh world; prints the screenshot path on success.
play() { # dir name extra-args...
  local dir=$1 name=$2; shift 2
  rm -rf $dir/run/screenshots $dir/run/saves/bench $dir/run/ciderlight-bench.txt
  (cd $dir && ./gradlew runClient $GRADLE "$@" > $OUT/$name.log 2>&1)
  local shots=($dir/run/screenshots/*.png)
  (( $#shots )) && print -r -- ${shots[-1]}
}
problems() { # log: lines worth a look (the Realms/signalling 401s come from the offline dev account)
  grep -E 'Metal rejected|failed assertion|-\[MTLDebug|Exception|Caused by|FAILURE' $1 | grep -vE 'MinecraftClientHttpException|Realms|status=401|^\s+at ' | sort | uniq -c | head -5
}
compare() { # name a b
  local r; r=$($IMGDIFF $2 $3 $OUT/$1.png) || { log "  $1: cannot compare"; return; }
  local mean=${${r#mean_abs=}%%/*}
  if (( mean > THRESHOLD )); then log "  $1: $r   <- look at $1.png"; else log "  $1: $r"; fi
}

# ---- scenes ----

log ""
log "scenes (mean absolute difference over $THRESHOLD/255 is flagged; animation alone stays under it in most scenes):"
if (( $#picked )); then run=($picked); elif (( ${+EVERY} )); then run=($ALL); else run=($CORE); fi
for s in $run; do
  scene $s
  shot=()
  for b in baseline current vanilla; do
    [[ $b == vanilla && $s != plain_* && $s != oit ]] && continue
    dir=$ROOT; [[ $b == baseline ]] && dir=$BASE_DIR
    extra=($args); [[ $b == vanilla ]] && extra=(-Pvanilla ${args:#-Pnoshaders})
    (( $#scene_opts )) && set_options $dir $scene_opts
    png=$(play $dir $s-$b -Pbench=12 -PbenchShot=true $extra)
    (( $#scene_opts )) && set_options $dir improvedTransparency:false
    if [[ -n $png ]]; then cp $png $OUT/$s-$b.png; shot+=$b; else log "  $s: no screenshot from $b, see $s-$b.log"; fi
    p=$(problems $OUT/$s-$b.log); [[ -n $p ]] && log "  $s ($b) log:"$'\n'"$p"
  done
  [[ ${shot[(Ie)baseline]} -gt 0 && ${shot[(Ie)current]} -gt 0 ]] && compare $s-cmp $OUT/$s-baseline.png $OUT/$s-current.png
  [[ ${shot[(Ie)vanilla]} -gt 0 && ${shot[(Ie)current]} -gt 0 ]] && compare $s-vanilla-cmp $OUT/$s-vanilla.png $OUT/$s-current.png
done

# ---- Metal API validation ----

if (( VALIDATE )); then
  log ""
  log "Metal API validation (this checkout):"
  for s in zoo oit; do
    scene $s
    (( $#scene_opts )) && set_options $ROOT $scene_opts
    play $ROOT $s-validate -Pbench=12 -Pvalidate $args >/dev/null
    (( $#scene_opts )) && set_options $ROOT improvedTransparency:false
    p=$(problems $OUT/$s-validate.log)
    log "  $s: ${p:-clean}"
  done
fi

# ---- performance ----

if (( PERF > 0 )); then
  log ""
  log "benchmark (trees and water scene, 20 s each):"
  bench() { # dir name extra...
    local dir=$1 name=$2; shift 2
    play $dir $name -Pbench=20 -PbenchTrees=true -PbenchWater=true "$@" >/dev/null
    log "  $name: $(cat $dir/run/ciderlight-bench.txt 2>/dev/null || echo "failed, see $name.log")"
  }
  bench $ROOT vanilla -Pvanilla
  for i in {1..$PERF}; do
    bench $BASE_DIR baseline-$i
    bench $ROOT current-$i
  done
fi
log ""
log "report: $REPORT"
