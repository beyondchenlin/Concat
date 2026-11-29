// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

import app.concat.editor.api.PackageInfo
import app.concat.editor.api.ParamInfo

/** Category identity stays stable when the app language changes. */
data class CatalogueCategoryId(val source: String, val reviewed: Boolean)
data class CatalogueCategoryLabel(val id: CatalogueCategoryId, val text: String)

/**
 * Display-only catalogue labels from the reviewed finite built-in inventory.
 * Every field is guarded by its original metadata. Unknown/vendor data is retained.
 * Never replace PackageInfo/ParamInfo fields with these strings: IDs, values and
 * original names still belong to requests and saved documents.
 */
fun MobileLocale.catalogueName(pkg: PackageInfo): String = when (pkg.id) {
    "concat.adjust" -> if (pkg.kind == "filter" && pkg.name == "Adjust") this.text("common.adjust") else pkg.name
    "concat.after-hours" -> if (pkg.kind == "filter" && pkg.name == "After Hours") this.text("bkcut.catalogue.afterHours.name") else pkg.name
    "concat.aquamarine" -> if (pkg.kind == "filter" && pkg.name == "Aquamarine") this.text("bkcut.catalogue.aquamarine.name") else pkg.name
    "concat.autumn" -> if (pkg.kind == "filter" && pkg.name == "Autumn") this.text("bkcut.catalogue.autumn.name") else pkg.name
    "concat.bass" -> if (pkg.kind == "audio" && pkg.name == "Bass") this.text("bkcut.catalogue.bass.name") else pkg.name
    "concat.beat-pulse" -> if (pkg.kind == "effect" && pkg.name == "Beat Pulse") this.text("bkcut.catalogue.beatPulse.name") else pkg.name
    "concat.beat-shake" -> if (pkg.kind == "effect" && pkg.name == "Beat Shake") this.text("bkcut.catalogue.beatShake.name") else pkg.name
    "concat.bleach-bypass" -> if (pkg.kind == "filter" && pkg.name == "Bleach Bypass") this.text("bkcut.catalogue.bleachBypass.name") else pkg.name
    "concat.blinds" -> if (pkg.kind == "transition" && pkg.name == "Blinds") this.text("bkcut.catalogue.blinds.name") else pkg.name
    "concat.bloom-pulse" -> if (pkg.kind == "effect" && pkg.name == "Bloom Pulse") this.text("bkcut.catalogue.bloomPulse.name") else pkg.name
    "concat.blur-dissolve" -> if (pkg.kind == "transition" && pkg.name == "Blur Dissolve") this.text("bkcut.catalogue.blurDissolve.name") else pkg.name
    "concat.blur-frame" -> if (pkg.kind == "effect" && pkg.name == "Blur Frame") this.text("bkcut.catalogue.blurFrame.name") else pkg.name
    "concat.blush" -> if (pkg.kind == "filter" && pkg.name == "Blush") this.text("bkcut.catalogue.blush.name") else pkg.name
    "concat.bright" -> if (pkg.kind == "audio" && pkg.name == "Bright") this.text("bkcut.catalogue.bright.name") else pkg.name
    "concat.bronze" -> if (pkg.kind == "filter" && pkg.name == "Bronze") this.text("bkcut.catalogue.bronze.name") else pkg.name
    "concat.cathedral" -> if (pkg.kind == "audio" && pkg.name == "Cathedral") this.text("bkcut.catalogue.cathedral.name") else pkg.name
    "concat.chipmunk" -> if (pkg.kind == "audio" && pkg.name == "Chipmunk") this.text("voices.styleChipmunk") else pkg.name
    "concat.chroma-key" -> if (pkg.kind == "effect" && pkg.name == "Chroma Key") this.text("clipInspector.chromaKey") else pkg.name
    "concat.chromatic-aberration" -> if (pkg.kind == "effect" && pkg.name == "Chromatic Aberration") this.text("bkcut.catalogue.chromaticAberration.name") else pkg.name
    "concat.city-lights" -> if (pkg.kind == "filter" && pkg.name == "City Lights") this.text("bkcut.catalogue.cityLights.name") else pkg.name
    "concat.classic-chrome" -> if (pkg.kind == "filter" && pkg.name == "Classic Chrome") this.text("bkcut.catalogue.classicChrome.name") else pkg.name
    "concat.clean" -> if (pkg.kind == "filter" && pkg.name == "Clean") this.text("bkcut.catalogue.clean.name") else pkg.name
    "concat.clock-wipe" -> if (pkg.kind == "transition" && pkg.name == "Clock Wipe") this.text("bkcut.catalogue.clockWipe.name") else pkg.name
    "concat.cloudless-sky" -> if (pkg.kind == "filter" && pkg.name == "Cloudless Sky") this.text("bkcut.catalogue.cloudlessSky.name") else pkg.name
    "concat.color-wheels" -> if (pkg.kind == "effect" && pkg.name == "Color Wheels") this.text("bkcut.catalogue.colorWheels.name") else pkg.name
    "concat.contrast" -> if (pkg.kind == "effect" && pkg.name == "Contrast") this.text("bkcut.catalogue.contrast.name") else pkg.name
    "concat.contrast-pop" -> if (pkg.kind == "filter" && pkg.name == "Contrast Pop") this.text("bkcut.catalogue.contrastPop.name") else pkg.name
    "concat.cool" -> if (pkg.kind == "filter" && pkg.name == "Cool") this.text("bkcut.catalogue.cool.name") else pkg.name
    "concat.cool-blue" -> if (pkg.kind == "filter" && pkg.name == "Cool Blue") this.text("bkcut.catalogue.coolBlue.name") else pkg.name
    "concat.corona" -> if (pkg.kind == "effect" && pkg.name == "Corona") this.text("bkcut.catalogue.corona.name") else pkg.name
    "concat.cube" -> if (pkg.kind == "transition" && pkg.name == "Cube") this.text("bkcut.catalogue.cube.name") else pkg.name
    "concat.curves" -> if (pkg.kind == "effect" && pkg.name == "Curves") this.text("keyframesPane.curves") else pkg.name
    "concat.cyberpunk" -> if (pkg.kind == "filter" && pkg.name == "Cyberpunk") this.text("bkcut.catalogue.cyberpunk.name") else pkg.name
    "concat.deep" -> if (pkg.kind == "audio" && pkg.name == "Deep") this.text("bkcut.catalogue.deep.name") else pkg.name
    "concat.delicious" -> if (pkg.kind == "filter" && pkg.name == "Delicious") this.text("bkcut.catalogue.delicious.name") else pkg.name
    "concat.denoise" -> if (pkg.kind == "audio" && pkg.name == "Noise Reduction") this.text("bkcut.catalogue.denoise.name") else pkg.name
    "concat.dissolve" -> if (pkg.kind == "transition" && pkg.name == "Dissolve") this.text("bkcut.catalogue.dissolve.name") else pkg.name
    "concat.distorted" -> if (pkg.kind == "audio" && pkg.name == "Distorted") this.text("bkcut.catalogue.distorted.name") else pkg.name
    "concat.doors" -> if (pkg.kind == "transition" && pkg.name == "Doors") this.text("bkcut.catalogue.doors.name") else pkg.name
    "concat.dreamy" -> if (pkg.kind == "filter" && pkg.name == "Dreamy") this.text("bkcut.catalogue.dreamy.name") else pkg.name
    "concat.duotone" -> if (pkg.kind == "effect" && pkg.name == "Duotone") this.text("bkcut.catalogue.duotone.name") else pkg.name
    "concat.echo" -> if (pkg.kind == "audio" && pkg.name == "Echo") this.text("bkcut.catalogue.echo.name") else pkg.name
    "concat.enhance-voice" -> if (pkg.kind == "audio" && pkg.name == "Enhance Voice") this.text("clipInspector.enhanceVoice") else pkg.name
    "concat.exposure" -> if (pkg.kind == "effect" && pkg.name == "Exposure") this.text("bkcut.catalogue.exposure.name") else pkg.name
    "concat.fade-black" -> if (pkg.kind == "transition" && pkg.name == "Fade to Black") this.text("bkcut.catalogue.fadeBlack.name") else pkg.name
    "concat.fade-white" -> if (pkg.kind == "transition" && pkg.name == "Fade to White") this.text("bkcut.catalogue.fadeWhite.name") else pkg.name
    "concat.falling-dust" -> if (pkg.kind == "filter" && pkg.name == "Falling Dust") this.text("bkcut.catalogue.fallingDust.name") else pkg.name
    "concat.film" -> if (pkg.kind == "filter" && pkg.name == "Film") this.text("bkcut.catalogue.film.name") else pkg.name
    "concat.film-burn" -> if (pkg.kind == "transition" && pkg.name == "Film Burn") this.text("bkcut.catalogue.filmBurn.name") else pkg.name
    "concat.film-grain" -> if (pkg.kind == "effect" && pkg.name == "Film Grain") this.text("bkcut.catalogue.filmGrain.name") else pkg.name
    "concat.fisheye" -> if (pkg.kind == "effect" && pkg.name == "Fisheye") this.text("bkcut.catalogue.fisheye.name") else pkg.name
    "concat.flash" -> if (pkg.kind == "effect" && pkg.name == "Flash") this.text("bkcut.catalogue.flash.name") else pkg.name
    "concat.flash-transition" -> if (pkg.kind == "transition" && pkg.name == "Flash") this.text("bkcut.catalogue.flashTransition.name") else pkg.name
    "concat.flicker" -> if (pkg.kind == "effect" && pkg.name == "Flicker") this.text("motion.flicker") else pkg.name
    "concat.fresh" -> if (pkg.kind == "filter" && pkg.name == "Fresh") this.text("bkcut.catalogue.fresh.name") else pkg.name
    "concat.gaussian-blur" -> if (pkg.kind == "effect" && pkg.name == "Gaussian Blur") this.text("bkcut.catalogue.gaussianBlur.name") else pkg.name
    "concat.glitch" -> if (pkg.kind == "effect" && pkg.name == "Glitch") this.text("bkcut.catalogue.glitch.name") else pkg.name
    "concat.glitch-transition" -> if (pkg.kind == "transition" && pkg.name == "Glitch") this.text("bkcut.catalogue.glitchTransition.name") else pkg.name
    "concat.glitch-warp" -> if (pkg.kind == "transition" && pkg.name == "Glitch Warp") this.text("bkcut.catalogue.glitchWarp.name") else pkg.name
    "concat.glow" -> if (pkg.kind == "effect" && pkg.name == "Glow") this.text("bkcut.catalogue.glow.name") else pkg.name
    "concat.golden-hour" -> if (pkg.kind == "filter" && pkg.name == "Golden Hour") this.text("bkcut.catalogue.goldenHour.name") else pkg.name
    "concat.halation" -> if (pkg.kind == "effect" && pkg.name == "Halation") this.text("bkcut.catalogue.halation.name") else pkg.name
    "concat.halftone" -> if (pkg.kind == "effect" && pkg.name == "Halftone") this.text("bkcut.catalogue.halftone.name") else pkg.name
    "concat.hall" -> if (pkg.kind == "audio" && pkg.name == "Hall") this.text("bkcut.catalogue.hall.name") else pkg.name
    "concat.high-contrast-mono" -> if (pkg.kind == "filter" && pkg.name == "High-Contrast Mono") this.text("bkcut.catalogue.highContrastMono.name") else pkg.name
    "concat.impact" -> if (pkg.kind == "effect" && pkg.name == "Impact") this.text("bkcut.catalogue.impact.name") else pkg.name
    "concat.indie" -> if (pkg.kind == "filter" && pkg.name == "Indie") this.text("bkcut.catalogue.indie.name") else pkg.name
    "concat.instant-print" -> if (pkg.kind == "filter" && pkg.name == "Instant Print") this.text("bkcut.catalogue.instantPrint.name") else pkg.name
    "concat.iris" -> if (pkg.kind == "transition" && pkg.name == "Iris") this.text("bkcut.catalogue.iris.name") else pkg.name
    "concat.kaleidoscope" -> if (pkg.kind == "effect" && pkg.name == "Kaleidoscope") this.text("bkcut.catalogue.kaleidoscope.name") else pkg.name
    "concat.landscape-pop" -> if (pkg.kind == "filter" && pkg.name == "Vivid Landscape") this.text("bkcut.catalogue.landscapePop.name") else pkg.name
    "concat.lens-flare" -> if (pkg.kind == "effect" && pkg.name == "Lens Flare") this.text("bkcut.catalogue.lensFlare.name") else pkg.name
    "concat.light-leak" -> if (pkg.kind == "effect" && pkg.name == "Light Leak") this.text("bkcut.catalogue.lightLeak.name") else pkg.name
    "concat.light-leak-flash" -> if (pkg.kind == "transition" && pkg.name == "Light Leak Flash") this.text("bkcut.catalogue.lightLeakFlash.name") else pkg.name
    "concat.light-leak-transition" -> if (pkg.kind == "transition" && pkg.name == "Light Leak") this.text("bkcut.catalogue.lightLeakTransition.name") else pkg.name
    "concat.linear-wipe" -> if (pkg.kind == "transition" && pkg.name == "Linear Wipe") this.text("bkcut.catalogue.linearWipe.name") else pkg.name
    "concat.linen" -> if (pkg.kind == "filter" && pkg.name == "Linen") this.text("bkcut.catalogue.linen.name") else pkg.name
    "concat.lofi" -> if (pkg.kind == "audio" && pkg.name == "Lo-fi") this.text("bkcut.catalogue.lofi.name") else pkg.name
    "concat.loudness" -> if (pkg.kind == "audio" && pkg.name == "Normalize Loudness") this.text("clipInspector.normalizeLoudness") else pkg.name
    "concat.luma-key" -> if (pkg.kind == "effect" && pkg.name == "Luma Key") this.text("bkcut.catalogue.lumaKey.name") else pkg.name
    "concat.luma-wipe" -> if (pkg.kind == "transition" && pkg.name == "Luma Wipe") this.text("bkcut.catalogue.lumaWipe.name") else pkg.name
    "concat.luminous" -> if (pkg.kind == "filter" && pkg.name == "Luminous") this.text("bkcut.catalogue.luminous.name") else pkg.name
    "concat.megaphone" -> if (pkg.kind == "audio" && pkg.name == "Megaphone") this.text("voices.styleMegaphone") else pkg.name
    "concat.mint-haze" -> if (pkg.kind == "filter" && pkg.name == "Mint Haze") this.text("bkcut.catalogue.mintHaze.name") else pkg.name
    "concat.mirror" -> if (pkg.kind == "effect" && pkg.name == "Mirror") this.text("mask.mirror") else pkg.name
    "concat.mono" -> if (pkg.kind == "filter" && pkg.name == "Mono") this.text("bkcut.catalogue.mono.name") else pkg.name
    "concat.moody" -> if (pkg.kind == "filter" && pkg.name == "Moody") this.text("bkcut.catalogue.moody.name") else pkg.name
    "concat.mosaic" -> if (pkg.kind == "transition" && pkg.name == "Mosaic") this.text("bkcut.catalogue.mosaic.name") else pkg.name
    "concat.motion-blur" -> if (pkg.kind == "effect" && pkg.name == "Motion Blur") this.text("bkcut.catalogue.motionBlur.name") else pkg.name
    "concat.natural" -> if (pkg.kind == "filter" && pkg.name == "Natural") this.text("bkcut.catalogue.natural.name") else pkg.name
    "concat.neon" -> if (pkg.kind == "filter" && pkg.name == "Neon") this.text("bkcut.catalogue.neon.name") else pkg.name
    "concat.night" -> if (pkg.kind == "filter" && pkg.name == "Night") this.text("bkcut.catalogue.night.name") else pkg.name
    "concat.noir" -> if (pkg.kind == "filter" && pkg.name == "Noir") this.text("bkcut.catalogue.noir.name") else pkg.name
    "concat.old-film" -> if (pkg.kind == "effect" && pkg.name == "Old Film") this.text("bkcut.catalogue.oldFilm.name") else pkg.name
    "concat.pink-fuzz" -> if (pkg.kind == "filter" && pkg.name == "Pink Fuzz") this.text("bkcut.catalogue.pinkFuzz.name") else pkg.name
    "concat.pitch" -> if (pkg.kind == "audio" && pkg.name == "Pitch") this.text("bkcut.catalogue.pitch.name") else pkg.name
    "concat.pixelate" -> if (pkg.kind == "effect" && pkg.name == "Pixelate") this.text("bkcut.catalogue.pixelate.name") else pkg.name
    "concat.plate" -> if (pkg.kind == "audio" && pkg.name == "Plate") this.text("bkcut.catalogue.plate.name") else pkg.name
    "concat.point-and-shoot" -> if (pkg.kind == "filter" && pkg.name == "Point and Shoot") this.text("bkcut.catalogue.pointAndShoot.name") else pkg.name
    "concat.posterize" -> if (pkg.kind == "effect" && pkg.name == "Posterize") this.text("bkcut.catalogue.posterize.name") else pkg.name
    "concat.prism-shake" -> if (pkg.kind == "effect" && pkg.name == "Prism Shake") this.text("bkcut.catalogue.prismShake.name") else pkg.name
    "concat.push" -> if (pkg.kind == "transition" && pkg.name == "Push") this.text("bkcut.catalogue.push.name") else pkg.name
    "concat.radio" -> if (pkg.kind == "audio" && pkg.name == "Radio") this.text("voices.styleRadio") else pkg.name
    "concat.remove-black" -> if (pkg.kind == "effect" && pkg.name == "Remove Black") this.text("bkcut.catalogue.removeBlack.name") else pkg.name
    "concat.retro-70s" -> if (pkg.kind == "filter" && pkg.name == "Retro 70s") this.text("bkcut.catalogue.retro70s.name") else pkg.name
    "concat.retro-cartoon" -> if (pkg.kind == "filter" && pkg.name == "Retro Cartoon") this.text("bkcut.catalogue.retroCartoon.name") else pkg.name
    "concat.rgb-flash" -> if (pkg.kind == "effect" && pkg.name == "RGB Flash") this.text("bkcut.catalogue.rgbFlash.name") else pkg.name
    "concat.rgb-split-wipe" -> if (pkg.kind == "transition" && pkg.name == "RGB Split") this.text("bkcut.catalogue.rgbSplitWipe.name") else pkg.name
    "concat.ripple" -> if (pkg.kind == "transition" && pkg.name == "Ripple") this.text("bkcut.catalogue.ripple.name") else pkg.name
    "concat.robot" -> if (pkg.kind == "audio" && pkg.name == "Robot") this.text("voices.styleRobot") else pkg.name
    "concat.room" -> if (pkg.kind == "audio" && pkg.name == "Room") this.text("bkcut.catalogue.room.name") else pkg.name
    "concat.rosy" -> if (pkg.kind == "filter" && pkg.name == "Rosy") this.text("bkcut.catalogue.rosy.name") else pkg.name
    "concat.saturation" -> if (pkg.kind == "effect" && pkg.name == "Saturation") this.text("bkcut.catalogue.saturation.name") else pkg.name
    "concat.sci-fi" -> if (pkg.kind == "filter" && pkg.name == "Sci-Fi") this.text("bkcut.catalogue.sciFi.name") else pkg.name
    "concat.shake" -> if (pkg.kind == "effect" && pkg.name == "Shake") this.text("bkcut.catalogue.shake.name") else pkg.name
    "concat.shape-wipe" -> if (pkg.kind == "transition" && pkg.name == "Shape Wipe") this.text("bkcut.catalogue.shapeWipe.name") else pkg.name
    "concat.sharpen" -> if (pkg.kind == "effect" && pkg.name == "Sharpen") this.text("bkcut.catalogue.sharpen.name") else pkg.name
    "concat.silver" -> if (pkg.kind == "filter" && pkg.name == "Silver") this.text("bkcut.catalogue.silver.name") else pkg.name
    "concat.slide" -> if (pkg.kind == "transition" && pkg.name == "Slide") this.text("bkcut.catalogue.slide.name") else pkg.name
    "concat.soft-light" -> if (pkg.kind == "filter" && pkg.name == "Soft Light") this.text("bkcut.catalogue.softLight.name") else pkg.name
    "concat.spin" -> if (pkg.kind == "transition" && pkg.name == "Spin") this.text("motion.spin") else pkg.name
    "concat.split-screen" -> if (pkg.kind == "effect" && pkg.name == "Split Screen") this.text("bkcut.catalogue.splitScreen.name") else pkg.name
    "concat.spooky" -> if (pkg.kind == "filter" && pkg.name == "Spooky") this.text("bkcut.catalogue.spooky.name") else pkg.name
    "concat.stadium" -> if (pkg.kind == "audio" && pkg.name == "Stadium") this.text("bkcut.catalogue.stadium.name") else pkg.name
    "concat.strobe" -> if (pkg.kind == "effect" && pkg.name == "Strobe") this.text("bkcut.catalogue.strobe.name") else pkg.name
    "concat.super-8" -> if (pkg.kind == "filter" && pkg.name == "Super 8") this.text("bkcut.catalogue.super8.name") else pkg.name
    "concat.sweet" -> if (pkg.kind == "audio" && pkg.name == "Sweet") this.text("bkcut.catalogue.sweet.name") else pkg.name
    "concat.swirl" -> if (pkg.kind == "transition" && pkg.name == "Swirl") this.text("bkcut.catalogue.swirl.name") else pkg.name
    "concat.teal-orange" -> if (pkg.kind == "filter" && pkg.name == "Teal & Orange") this.text("bkcut.catalogue.tealOrange.name") else pkg.name
    "concat.telephone" -> if (pkg.kind == "audio" && pkg.name == "Telephone") this.text("voices.styleTelephone") else pkg.name
    "concat.treble" -> if (pkg.kind == "audio" && pkg.name == "Treble") this.text("bkcut.catalogue.treble.name") else pkg.name
    "concat.tropical" -> if (pkg.kind == "filter" && pkg.name == "Tropical") this.text("bkcut.catalogue.tropical.name") else pkg.name
    "concat.underwater" -> if (pkg.kind == "audio" && pkg.name == "Underwater") this.text("bkcut.catalogue.underwater.name") else pkg.name
    "concat.vaporwave" -> if (pkg.kind == "filter" && pkg.name == "Vaporwave") this.text("bkcut.catalogue.vaporwave.name") else pkg.name
    "concat.vhs" -> if (pkg.kind == "filter" && pkg.name == "VHS") this.text("bkcut.catalogue.vhs.name") else pkg.name
    "concat.vhs-tracking" -> if (pkg.kind == "effect" && pkg.name == "VHS Tracking") this.text("bkcut.catalogue.vhsTracking.name") else pkg.name
    "concat.vibrance" -> if (pkg.kind == "filter" && pkg.name == "Vibrance") this.text("bkcut.catalogue.vibrance.name") else pkg.name
    "concat.vignette" -> if (pkg.kind == "effect" && pkg.name == "Vignette") this.text("bkcut.catalogue.vignette.name") else pkg.name
    "concat.vintage" -> if (pkg.kind == "filter" && pkg.name == "Vintage") this.text("bkcut.catalogue.vintage.name") else pkg.name
    "concat.vinyl" -> if (pkg.kind == "audio" && pkg.name == "Vinyl") this.text("bkcut.catalogue.vinyl.name") else pkg.name
    "concat.vivid" -> if (pkg.kind == "filter" && pkg.name == "Vivid") this.text("bkcut.catalogue.vivid.name") else pkg.name
    "concat.walnut" -> if (pkg.kind == "filter" && pkg.name == "Walnut") this.text("bkcut.catalogue.walnut.name") else pkg.name
    "concat.warm" -> if (pkg.kind == "filter" && pkg.name == "Warm") this.text("bkcut.catalogue.warm.name") else pkg.name
    "concat.wet-street" -> if (pkg.kind == "filter" && pkg.name == "Wet Street") this.text("bkcut.catalogue.wetStreet.name") else pkg.name
    "concat.whip-pan" -> if (pkg.kind == "transition" && pkg.name == "Whip Pan") this.text("bkcut.catalogue.whipPan.name") else pkg.name
    "concat.whisper" -> if (pkg.kind == "audio" && pkg.name == "Whisper") this.text("bkcut.catalogue.whisper.name") else pkg.name
    "concat.white-balance" -> if (pkg.kind == "effect" && pkg.name == "White Balance") this.text("bkcut.catalogue.whiteBalance.name") else pkg.name
    "concat.whitewash" -> if (pkg.kind == "filter" && pkg.name == "Whitewash") this.text("bkcut.catalogue.whitewash.name") else pkg.name
    "concat.window-seat" -> if (pkg.kind == "filter" && pkg.name == "Window Seat") this.text("bkcut.catalogue.windowSeat.name") else pkg.name
    "concat.winter-cool" -> if (pkg.kind == "filter" && pkg.name == "Winter Cool") this.text("bkcut.catalogue.winterCool.name") else pkg.name
    "concat.zoom-blur" -> if (pkg.kind == "effect" && pkg.name == "Zoom Blur") this.text("bkcut.catalogue.zoomBlur.name") else pkg.name
    "concat.zoom-blur-transition" -> if (pkg.kind == "transition" && pkg.name == "Zoom Blur") this.text("bkcut.catalogue.zoomBlurTransition.name") else pkg.name
    "concat.zoom-pulse" -> if (pkg.kind == "effect" && pkg.name == "Zoom Pulse") this.text("bkcut.catalogue.zoomPulse.name") else pkg.name
    "concat.zoom-transition" -> if (pkg.kind == "transition" && pkg.name == "Zoom") this.text("bkcut.catalogue.zoomTransition.name") else pkg.name
    else -> pkg.name
}

private fun MobileLocale.catalogueCategoryText(pkg: PackageInfo): String? = when (pkg.id) {
    "concat.adjust" -> if (pkg.kind == "filter" && pkg.category == "Adjust") this.text("common.adjust") else null
    "concat.after-hours" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.aquamarine" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.autumn" -> if (pkg.kind == "filter" && pkg.category == "Scenery") this.text("bkcut.catalogue.category.scenery") else null
    "concat.bass" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.beat-pulse" -> if (pkg.kind == "effect" && pkg.category == "Flash") this.text("bkcut.catalogue.category.flash") else null
    "concat.beat-shake" -> if (pkg.kind == "effect" && pkg.category == "Shake") this.text("bkcut.catalogue.category.shake") else null
    "concat.bleach-bypass" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.blinds" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.bloom-pulse" -> if (pkg.kind == "effect" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.blur-dissolve" -> if (pkg.kind == "transition" && pkg.category == "Dissolve") this.text("bkcut.catalogue.category.dissolve") else null
    "concat.blur-frame" -> if (pkg.kind == "effect" && pkg.category == "Blur") this.text("shapePanel.blur") else null
    "concat.blush" -> if (pkg.kind == "filter" && pkg.category == "Portrait") this.text("bkcut.catalogue.category.portrait") else null
    "concat.bright" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.bronze" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.cathedral" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.chipmunk" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.chroma-key" -> if (pkg.kind == "effect" && pkg.category == "Cutout") this.text("bkcut.catalogue.category.cutout") else null
    "concat.chromatic-aberration" -> if (pkg.kind == "effect" && pkg.category == "Distort") this.text("bkcut.catalogue.category.distort") else null
    "concat.city-lights" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.classic-chrome" -> if (pkg.kind == "filter" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.clean" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.clock-wipe" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.cloudless-sky" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.color-wheels" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.contrast" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.contrast-pop" -> if (pkg.kind == "filter" && pkg.category == "Color") this.text("common.color") else null
    "concat.cool" -> if (pkg.kind == "filter" && pkg.category == "Color") this.text("common.color") else null
    "concat.cool-blue" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.corona" -> if (pkg.kind == "effect" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.cube" -> if (pkg.kind == "transition" && pkg.category == "Spin") this.text("motion.spin") else null
    "concat.curves" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.cyberpunk" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.deep" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.delicious" -> if (pkg.kind == "filter" && pkg.category == "Food") this.text("bkcut.catalogue.category.food") else null
    "concat.denoise" -> if (pkg.kind == "audio" && pkg.category == "Clean") this.text("bkcut.catalogue.category.clean") else null
    "concat.dissolve" -> if (pkg.kind == "transition" && pkg.category == "Basic") this.text("configPane.basic") else null
    "concat.distorted" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.doors" -> if (pkg.kind == "transition" && pkg.category == "Slide") this.text("bkcut.catalogue.category.slide") else null
    "concat.dreamy" -> if (pkg.kind == "filter" && pkg.category == "Vibe") this.text("bkcut.catalogue.category.vibe") else null
    "concat.duotone" -> if (pkg.kind == "effect" && pkg.category == "Stylize") this.text("bkcut.catalogue.category.stylize") else null
    "concat.echo" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.enhance-voice" -> if (pkg.kind == "audio" && pkg.category == "Clean") this.text("bkcut.catalogue.category.clean") else null
    "concat.exposure" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.fade-black" -> if (pkg.kind == "transition" && pkg.category == "Basic") this.text("configPane.basic") else null
    "concat.fade-white" -> if (pkg.kind == "transition" && pkg.category == "Basic") this.text("configPane.basic") else null
    "concat.falling-dust" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.film" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.film-burn" -> if (pkg.kind == "transition" && pkg.category == "Dissolve") this.text("bkcut.catalogue.category.dissolve") else null
    "concat.film-grain" -> if (pkg.kind == "effect" && pkg.category == "Stylize") this.text("bkcut.catalogue.category.stylize") else null
    "concat.fisheye" -> if (pkg.kind == "effect" && pkg.category == "Distort") this.text("bkcut.catalogue.category.distort") else null
    "concat.flash" -> if (pkg.kind == "effect" && pkg.category == "Flash") this.text("bkcut.catalogue.category.flash") else null
    "concat.flash-transition" -> if (pkg.kind == "transition" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.flicker" -> if (pkg.kind == "effect" && pkg.category == "Flash") this.text("bkcut.catalogue.category.flash") else null
    "concat.fresh" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.gaussian-blur" -> if (pkg.kind == "effect" && pkg.category == "Blur") this.text("shapePanel.blur") else null
    "concat.glitch" -> if (pkg.kind == "effect" && pkg.category == "Glitch") this.text("bkcut.catalogue.category.glitch") else null
    "concat.glitch-transition" -> if (pkg.kind == "transition" && pkg.category == "Glitch") this.text("bkcut.catalogue.category.glitch") else null
    "concat.glitch-warp" -> if (pkg.kind == "transition" && pkg.category == "Glitch") this.text("bkcut.catalogue.category.glitch") else null
    "concat.glow" -> if (pkg.kind == "effect" && pkg.category == "Stylize") this.text("bkcut.catalogue.category.stylize") else null
    "concat.golden-hour" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.halation" -> if (pkg.kind == "effect" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.halftone" -> if (pkg.kind == "effect" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.hall" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.high-contrast-mono" -> if (pkg.kind == "filter" && pkg.category == "Black & White") this.text("bkcut.catalogue.category.blackWhite") else null
    "concat.impact" -> if (pkg.kind == "effect" && pkg.category == "Shake") this.text("bkcut.catalogue.category.shake") else null
    "concat.indie" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.instant-print" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.iris" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.kaleidoscope" -> if (pkg.kind == "effect" && pkg.category == "Split & Mirror") this.text("bkcut.catalogue.category.splitMirror") else null
    "concat.landscape-pop" -> if (pkg.kind == "filter" && pkg.category == "Scenery") this.text("bkcut.catalogue.category.scenery") else null
    "concat.lens-flare" -> if (pkg.kind == "effect" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.light-leak" -> if (pkg.kind == "effect" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.light-leak-flash" -> if (pkg.kind == "transition" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.light-leak-transition" -> if (pkg.kind == "transition" && pkg.category == "Light") this.text("bkcut.catalogue.category.light") else null
    "concat.linear-wipe" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.linen" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.lofi" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.loudness" -> if (pkg.kind == "audio" && pkg.category == "Clean") this.text("bkcut.catalogue.category.clean") else null
    "concat.luma-key" -> if (pkg.kind == "effect" && pkg.category == "Cutout") this.text("bkcut.catalogue.category.cutout") else null
    "concat.luma-wipe" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.luminous" -> if (pkg.kind == "filter" && pkg.category == "Portrait") this.text("bkcut.catalogue.category.portrait") else null
    "concat.megaphone" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.mint-haze" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.mirror" -> if (pkg.kind == "effect" && pkg.category == "Split & Mirror") this.text("bkcut.catalogue.category.splitMirror") else null
    "concat.mono" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.moody" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.mosaic" -> if (pkg.kind == "transition" && pkg.category == "Dissolve") this.text("bkcut.catalogue.category.dissolve") else null
    "concat.motion-blur" -> if (pkg.kind == "effect" && pkg.category == "Blur") this.text("shapePanel.blur") else null
    "concat.natural" -> if (pkg.kind == "filter" && pkg.category == "Portrait") this.text("bkcut.catalogue.category.portrait") else null
    "concat.neon" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.night" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.noir" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.old-film" -> if (pkg.kind == "effect" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.pink-fuzz" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.pitch" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.pixelate" -> if (pkg.kind == "effect" && pkg.category == "Distort") this.text("bkcut.catalogue.category.distort") else null
    "concat.plate" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.point-and-shoot" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.posterize" -> if (pkg.kind == "effect" && pkg.category == "Stylize") this.text("bkcut.catalogue.category.stylize") else null
    "concat.prism-shake" -> if (pkg.kind == "effect" && pkg.category == "Shake") this.text("bkcut.catalogue.category.shake") else null
    "concat.push" -> if (pkg.kind == "transition" && pkg.category == "Slide") this.text("bkcut.catalogue.category.slide") else null
    "concat.radio" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.remove-black" -> if (pkg.kind == "effect" && pkg.category == "Cutout") this.text("bkcut.catalogue.category.cutout") else null
    "concat.retro-70s" -> if (pkg.kind == "filter" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.retro-cartoon" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.rgb-flash" -> if (pkg.kind == "effect" && pkg.category == "Flash") this.text("bkcut.catalogue.category.flash") else null
    "concat.rgb-split-wipe" -> if (pkg.kind == "transition" && pkg.category == "Glitch") this.text("bkcut.catalogue.category.glitch") else null
    "concat.ripple" -> if (pkg.kind == "transition" && pkg.category == "Distort") this.text("bkcut.catalogue.category.distort") else null
    "concat.robot" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.room" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.rosy" -> if (pkg.kind == "filter" && pkg.category == "Portrait") this.text("bkcut.catalogue.category.portrait") else null
    "concat.saturation" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.sci-fi" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.shake" -> if (pkg.kind == "effect" && pkg.category == "Shake") this.text("bkcut.catalogue.category.shake") else null
    "concat.shape-wipe" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.sharpen" -> if (pkg.kind == "effect" && pkg.category == "Basic") this.text("configPane.basic") else null
    "concat.silver" -> if (pkg.kind == "filter" && pkg.category == "Black & White") this.text("bkcut.catalogue.category.blackWhite") else null
    "concat.slide" -> if (pkg.kind == "transition" && pkg.category == "Slide") this.text("bkcut.catalogue.category.slide") else null
    "concat.soft-light" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.spin" -> if (pkg.kind == "transition" && pkg.category == "Spin") this.text("motion.spin") else null
    "concat.split-screen" -> if (pkg.kind == "effect" && pkg.category == "Split & Mirror") this.text("bkcut.catalogue.category.splitMirror") else null
    "concat.spooky" -> if (pkg.kind == "filter" && pkg.category == "Stylised") this.text("bkcut.catalogue.category.stylised") else null
    "concat.stadium" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.strobe" -> if (pkg.kind == "effect" && pkg.category == "Flash") this.text("bkcut.catalogue.category.flash") else null
    "concat.super-8" -> if (pkg.kind == "filter" && pkg.category == "Film") this.text("bkcut.catalogue.category.film") else null
    "concat.sweet" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.swirl" -> if (pkg.kind == "transition" && pkg.category == "Spin") this.text("motion.spin") else null
    "concat.teal-orange" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.telephone" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.treble" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.tropical" -> if (pkg.kind == "filter" && pkg.category == "Scenery") this.text("bkcut.catalogue.category.scenery") else null
    "concat.underwater" -> if (pkg.kind == "audio" && pkg.category == "Space") this.text("bkcut.catalogue.category.space") else null
    "concat.vaporwave" -> if (pkg.kind == "filter" && pkg.category == "Vibe") this.text("bkcut.catalogue.category.vibe") else null
    "concat.vhs" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.vhs-tracking" -> if (pkg.kind == "effect" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.vibrance" -> if (pkg.kind == "filter" && pkg.category == "Color") this.text("common.color") else null
    "concat.vignette" -> if (pkg.kind == "effect" && pkg.category == "Stylize") this.text("bkcut.catalogue.category.stylize") else null
    "concat.vintage" -> if (pkg.kind == "filter" && pkg.category == "Retro") this.text("bkcut.catalogue.category.retro") else null
    "concat.vinyl" -> if (pkg.kind == "audio" && pkg.category == "Tone") this.text("bkcut.catalogue.category.tone") else null
    "concat.vivid" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.walnut" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.warm" -> if (pkg.kind == "filter" && pkg.category == "Color") this.text("common.color") else null
    "concat.wet-street" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.whip-pan" -> if (pkg.kind == "transition" && pkg.category == "Wipe") this.text("bkcut.catalogue.category.wipe") else null
    "concat.whisper" -> if (pkg.kind == "audio" && pkg.category == "Voice") this.text("speech.voice") else null
    "concat.white-balance" -> if (pkg.kind == "effect" && pkg.category == "Color") this.text("common.color") else null
    "concat.whitewash" -> if (pkg.kind == "filter" && pkg.category == "Everyday") this.text("bkcut.catalogue.category.everyday") else null
    "concat.window-seat" -> if (pkg.kind == "filter" && pkg.category == "Cinematic") this.text("bkcut.catalogue.category.cinematic") else null
    "concat.winter-cool" -> if (pkg.kind == "filter" && pkg.category == "Scenery") this.text("bkcut.catalogue.category.scenery") else null
    "concat.zoom-blur" -> if (pkg.kind == "effect" && pkg.category == "Blur") this.text("shapePanel.blur") else null
    "concat.zoom-blur-transition" -> if (pkg.kind == "transition" && pkg.category == "Zoom") this.text("bkcut.catalogue.category.zoom") else null
    "concat.zoom-pulse" -> if (pkg.kind == "effect" && pkg.category == "Shake") this.text("bkcut.catalogue.category.shake") else null
    "concat.zoom-transition" -> if (pkg.kind == "transition" && pkg.category == "Zoom") this.text("bkcut.catalogue.category.zoom") else null
    else -> null
}

fun MobileLocale.catalogueCategory(pkg: PackageInfo): CatalogueCategoryLabel {
    val translated = catalogueCategoryText(pkg)
    return CatalogueCategoryLabel(
        CatalogueCategoryId(pkg.category, reviewed = translated != null),
        translated ?: pkg.category,
    )
}

fun MobileLocale.catalogueDescription(pkg: PackageInfo): String = when (pkg.id) {
    "concat.adjust" -> if (pkg.kind == "filter" && pkg.description == "The manual colour panel every picture clip carries: exposure, tone, balance, sharpness and edge.") this.text("bkcut.catalogue.adjust.description") else pkg.description
    "concat.after-hours" -> if (pkg.kind == "filter" && pkg.description == "Deep blacks, a cool cast over everything but the lamps, colour low, a little grain. Late-night desk and monologue footage.") this.text("bkcut.catalogue.afterHours.description") else pkg.description
    "concat.aquamarine" -> if (pkg.kind == "filter" && pkg.description == "Water and sky turned aquamarine and brightened, sand and skin left warm and clean. The beach-day look creators reach for first.") this.text("bkcut.catalogue.aquamarine.description") else pkg.description
    "concat.autumn" -> if (pkg.kind == "filter" && pkg.description == "Greens pulled toward amber, the picture dipped in fall light.") this.text("bkcut.catalogue.autumn.description") else pkg.description
    "concat.bass" -> if (pkg.kind == "audio" && pkg.description == "More low end.") this.text("bkcut.catalogue.bass.description") else pkg.description
    "concat.beat-pulse" -> if (pkg.kind == "effect" && pkg.description == "The picture brightens on every beat of a tempo and falls back between them. Put the clip where the first beat lands.") this.text("bkcut.catalogue.beatPulse.description") else pkg.description
    "concat.beat-shake" -> if (pkg.kind == "effect" && pkg.description == "A hit on every beat at the tempo you set, each knocked a different way, from the moment the clip or layer starts.") this.text("bkcut.catalogue.beatShake.description") else pkg.description
    "concat.bleach-bypass" -> if (pkg.kind == "filter" && pkg.description == "The silver-retention film process: colour washed out, contrast pushed hard.") this.text("bkcut.catalogue.bleachBypass.description") else pkg.description
    "concat.blinds" -> if (pkg.kind == "transition" && pkg.description == "The frame turns over in strips like window blinds, one after another, the next shot on their backs.") this.text("bkcut.catalogue.blinds.description") else pkg.description
    "concat.bloom-pulse" -> if (pkg.kind == "effect" && pkg.description == "A soft bloom over the highlights that breathes in and out.") this.text("bkcut.catalogue.bloomPulse.description") else pkg.description
    "concat.blur-dissolve" -> if (pkg.kind == "transition" && pkg.description == "Both shots go soft towards the cut and the swap happens inside the blur, then the next one comes back into focus.") this.text("bkcut.catalogue.blurDissolve.description") else pkg.description
    "concat.blur-frame" -> if (pkg.kind == "effect" && pkg.description == "The picture shrunk in the middle of the frame over a blurred, enlarged copy of itself, with a soft shadow round its edge.") this.text("bkcut.catalogue.blurFrame.description") else pkg.description
    "concat.blush" -> if (pkg.kind == "filter" && pkg.description == "Skin warmed toward peach and softened, shadows lifted so lines ease, contrast low. Portraits and talking heads; it is meant to run at half strength.") this.text("bkcut.catalogue.blush.description") else pkg.description
    "concat.bright" -> if (pkg.kind == "audio" && pkg.description == "Air and presence: a lift above six kilohertz.") this.text("bkcut.catalogue.bright.description") else pkg.description
    "concat.bronze" -> if (pkg.kind == "filter" && pkg.description == "Sepia that keeps its contrast and its highlights, so it reads as old film rather than a brown wash.") this.text("bkcut.catalogue.bronze.description") else pkg.description
    "concat.cathedral" -> if (pkg.kind == "audio" && pkg.description == "Stone and height: reflections that take a while to arrive.") this.text("bkcut.catalogue.cathedral.description") else pkg.description
    "concat.chipmunk" -> if (pkg.kind == "audio" && pkg.description == "Higher and squeakier.") this.text("bkcut.catalogue.chipmunk.description") else pkg.description
    "concat.chroma-key" -> if (pkg.kind == "effect" && pkg.description == "Keys out a green or blue screen - found by itself, or the colour picked off the picture - even where it is unevenly lit, cleaning its colour off the edges and the spill off the subject. For a black background, use Remove Black.") this.text("bkcut.catalogue.chromaKey.description") else pkg.description
    "concat.chromatic-aberration" -> if (pkg.kind == "effect" && pkg.description == "Red and blue pulled apart towards the edges, the colour fringing of a cheap lens.") this.text("bkcut.catalogue.chromaticAberration.description") else pkg.description
    "concat.city-lights" -> if (pkg.kind == "filter" && pkg.description == "Night city: the lights and signs made vivid and blooming, blacks kept deep and cool, faces left clean. Made for the strip.") this.text("bkcut.catalogue.cityLights.description") else pkg.description
    "concat.classic-chrome" -> if (pkg.kind == "filter" && pkg.description == "Muted highlights and deep, open shadows: the restrained look of a classic colour negative.") this.text("bkcut.catalogue.classicChrome.description") else pkg.description
    "concat.clean" -> if (pkg.kind == "filter" && pkg.description == "Barely there: neutral, a gentle curve, a touch more colour, and the reds calmed so a face reads even. What a talking head wants.") this.text("bkcut.catalogue.clean.description") else pkg.description
    "concat.clock-wipe" -> if (pkg.kind == "transition" && pkg.description == "A hand sweeps once round the face of the frame from twelve, leaving the next shot behind it.") this.text("bkcut.catalogue.clockWipe.description") else pkg.description
    "concat.cloudless-sky" -> if (pkg.kind == "filter" && pkg.description == "Skies deeper and bluer, foliage cooler and calmer, the rest of the picture and every face untouched. Travel footage.") this.text("bkcut.catalogue.cloudlessSky.description") else pkg.description
    "concat.color-wheels" -> if (pkg.kind == "effect" && pkg.description == "Lift, gamma and gain: the shadows, midtones and highlights each pushed towards a hue and made brighter or darker.") this.text("bkcut.catalogue.colorWheels.description") else pkg.description
    "concat.contrast" -> if (pkg.kind == "effect" && pkg.description == "More or less contrast in stops about middle grey, highlights past white kept and black never crushed.") this.text("bkcut.catalogue.contrast.description") else pkg.description
    "concat.contrast-pop" -> if (pkg.kind == "filter" && pkg.description == "Deeper shadows, brighter highlights.") this.text("bkcut.catalogue.contrastPop.description") else pkg.description
    "concat.cool" -> if (pkg.kind == "filter" && pkg.description == "Shifts the picture towards daylight shade.") this.text("bkcut.catalogue.cool.description") else pkg.description
    "concat.cool-blue" -> if (pkg.kind == "filter" && pkg.description == "Blue in the shadows and midtones, highlights and skin left neutral, contrast up. Cities at dusk.") this.text("bkcut.catalogue.coolBlue.description") else pkg.description
    "concat.corona" -> if (pkg.kind == "effect" && pkg.description == "A cool blue-white corona gathered off the picture's blown highlights by a golden-angle spiral blur - built from nothing, not a port of the stock halation.") this.text("bkcut.catalogue.corona.description") else pkg.description
    "concat.cube" -> if (pkg.kind == "transition" && pkg.description == "The two shots are neighbouring faces of a box that turns a quarter of the way round, with the turning-away face falling into shade.") this.text("bkcut.catalogue.cube.description") else pkg.description
    "concat.curves" -> if (pkg.kind == "effect" && pkg.description == "The picture's levels bent along curves you draw: luma for brightness alone, then red, green and blue.") this.text("bkcut.catalogue.curves.description") else pkg.description
    "concat.cyberpunk" -> if (pkg.kind == "filter" && pkg.description == "Magenta into the shadows, cyan into the light, pushed hard and neon-bright.") this.text("bkcut.catalogue.cyberpunk.description") else pkg.description
    "concat.deep" -> if (pkg.kind == "audio" && pkg.description == "Lower and fuller.") this.text("bkcut.catalogue.deep.description") else pkg.description
    "concat.delicious" -> if (pkg.kind == "filter" && pkg.description == "Warm and saturated, the appetising push every food shot wants.") this.text("bkcut.catalogue.delicious.description") else pkg.description
    "concat.denoise" -> if (pkg.kind == "audio" && pkg.description == "Takes the hum and hiss out from under the voice.") this.text("bkcut.catalogue.denoise.description") else pkg.description
    "concat.dissolve" -> if (pkg.kind == "transition" && pkg.description == "One shot melts evenly into the next.") this.text("bkcut.catalogue.dissolve.description") else pkg.description
    "concat.distorted" -> if (pkg.kind == "audio" && pkg.description == "Driven hard and clipped.") this.text("bkcut.catalogue.distorted.description") else pkg.description
    "concat.doors" -> if (pkg.kind == "transition" && pkg.description == "The last shot splits down the middle and both halves slide away, opening onto the next one - or the next shot closes in from both sides.") this.text("bkcut.catalogue.doors.description") else pkg.description
    "concat.dreamy" -> if (pkg.kind == "filter" && pkg.description == "A soft, hazy bloom over lifted pastel blacks.") this.text("bkcut.catalogue.dreamy.description") else pkg.description
    "concat.duotone" -> if (pkg.kind == "effect" && pkg.description == "The picture printed in two colours: one for the shadows and one for the highlights, blended through the tones between.") this.text("bkcut.catalogue.duotone.description") else pkg.description
    "concat.echo" -> if (pkg.kind == "audio" && pkg.description == "One repeat, fading.") this.text("bkcut.catalogue.echo.description") else pkg.description
    "concat.enhance-voice" -> if (pkg.kind == "audio" && pkg.description == "Clears the room out of a recording: rumble, hiss, sibilance and uneven level.") this.text("bkcut.catalogue.enhanceVoice.description") else pkg.description
    "concat.exposure" -> if (pkg.kind == "effect" && pkg.description == "Brighter or darker by stops of light, as the lens would make it, highlights kept.") this.text("bkcut.catalogue.exposure.description") else pkg.description
    "concat.fade-black" -> if (pkg.kind == "transition" && pkg.description == "The outgoing shot fades down to black, then the incoming one fades up out of it.") this.text("bkcut.catalogue.fadeBlack.description") else pkg.description
    "concat.fade-white" -> if (pkg.kind == "transition" && pkg.description == "The outgoing shot fades up to white, then the incoming one fades down out of it.") this.text("bkcut.catalogue.fadeWhite.description") else pkg.description
    "concat.falling-dust" -> if (pkg.kind == "filter" && pkg.description == "A warm fade with dust drifting down through it and a light leak in one corner. The CPU shows the fade and a whisper of noise.") this.text("bkcut.catalogue.fallingDust.description") else pkg.description
    "concat.film" -> if (pkg.kind == "filter" && pkg.description == "A film curve with a real toe and shoulder, warm halation around the lights, and grain that moves. Print stock, not a filter.") this.text("bkcut.catalogue.film.description") else pkg.description
    "concat.film-burn" -> if (pkg.kind == "transition" && pkg.description == "A warm over-exposed flash burns through the cut.") this.text("bkcut.catalogue.filmBurn.description") else pkg.description
    "concat.film-grain" -> if (pkg.kind == "effect" && pkg.description == "Dancing grain, the texture of film stock.") this.text("bkcut.catalogue.filmGrain.description") else pkg.description
    "concat.fisheye" -> if (pkg.kind == "effect" && pkg.description == "The bulge of a very wide lens.") this.text("bkcut.catalogue.fisheye.description") else pkg.description
    "concat.flash" -> if (pkg.kind == "effect" && pkg.description == "One burst of light when the clip or layer starts, fading back to the picture. Drop it on the beat.") this.text("bkcut.catalogue.flash.description") else pkg.description
    "concat.flash-transition" -> if (pkg.kind == "transition" && pkg.description == "A quick burst of light hides the cut: the last shot blows out and the next one comes out of the glare.") this.text("bkcut.catalogue.flashTransition.description") else pkg.description
    "concat.flicker" -> if (pkg.kind == "effect" && pkg.description == "The light stutters and dips at random, like a failing bulb or an old projector.") this.text("bkcut.catalogue.flicker.description") else pkg.description
    "concat.fresh" -> if (pkg.kind == "filter" && pkg.description == "Daylight footage made to pop: midtones lifted, colour brought up where it is muted, a breath of mint in the brightest whites, skin left alone.") this.text("bkcut.catalogue.fresh.description") else pkg.description
    "concat.gaussian-blur" -> if (pkg.kind == "effect" && pkg.description == "A soft, even blur.") this.text("bkcut.catalogue.gaussianBlur.description") else pkg.description
    "concat.glitch" -> if (pkg.kind == "effect" && pkg.description == "A broken signal: blocks of the picture jump sideways, lines tear, colours slip apart and scan lines show.") this.text("bkcut.catalogue.glitch.description") else pkg.description
    "concat.glitch-transition" -> if (pkg.kind == "transition" && pkg.description == "The picture breaks into torn bands that jump sideways and flicker between the two shots until the next one holds.") this.text("bkcut.catalogue.glitchTransition.description") else pkg.description
    "concat.glitch-warp" -> if (pkg.kind == "transition" && pkg.description == "Chromatic slice tear and digital pixel displacement transition.") this.text("bkcut.catalogue.glitchWarp.description") else pkg.description
    "concat.glow" -> if (pkg.kind == "effect" && pkg.description == "A soft bloom around the bright parts of the picture.") this.text("bkcut.catalogue.glow.description") else pkg.description
    "concat.golden-hour" -> if (pkg.kind == "filter" && pkg.description == "Late light: a warm balance that keeps its brightness, orange in the highlights, a whisper of magenta in the shadows, blacks lifted a touch.") this.text("bkcut.catalogue.goldenHour.description") else pkg.description
    "concat.halation" -> if (pkg.kind == "effect" && pkg.description == "The red-orange halo film lays around its blown highlights, where light passes through the emulsion, scatters off the backing and comes back.") this.text("bkcut.catalogue.halation.description") else pkg.description
    "concat.halftone" -> if (pkg.kind == "effect" && pkg.description == "The picture reduced to a grid of black and white dots.") this.text("bkcut.catalogue.halftone.description") else pkg.description
    "concat.hall" -> if (pkg.kind == "audio" && pkg.description == "A concert hall: long, even reflections.") this.text("bkcut.catalogue.hall.description") else pkg.description
    "concat.high-contrast-mono" -> if (pkg.kind == "filter" && pkg.description == "Black and white pushed hard: deep blacks, bright whites, nothing in between.") this.text("bkcut.catalogue.highContrastMono.description") else pkg.description
    "concat.impact" -> if (pkg.kind == "effect" && pkg.description == "One hard hit when the clip or layer starts: the frame jolts, punches in and rings out. Drop it on the beat.") this.text("bkcut.catalogue.impact.description") else pkg.description
    "concat.indie" -> if (pkg.kind == "filter" && pkg.description == "Muted and green-teal through the midtones, a gentle film curve, warmth only where a face is. The quiet grade of an indie film.") this.text("bkcut.catalogue.indie.description") else pkg.description
    "concat.instant-print" -> if (pkg.kind == "filter" && pkg.description == "The instant print: a cream matte, warm highlights, cyan creeping into the shadows, a little softness in the corners.") this.text("bkcut.catalogue.instantPrint.description") else pkg.description
    "concat.iris" -> if (pkg.kind == "transition" && pkg.description == "A round opening grows from the centre until the next shot fills the frame.") this.text("bkcut.catalogue.iris.description") else pkg.description
    "concat.kaleidoscope" -> if (pkg.kind == "effect" && pkg.description == "The picture reflected round the centre into a ring of mirrored slices that can turn slowly.") this.text("bkcut.catalogue.kaleidoscope.description") else pkg.description
    "concat.landscape-pop" -> if (pkg.kind == "filter" && pkg.description == "Greens and blues pushed richer, the punch a travel shot wants.") this.text("bkcut.catalogue.landscapePop.description") else pkg.description
    "concat.lens-flare" -> if (pkg.kind == "effect" && pkg.description == "A bright light shining into the lens: a glowing source, a streak across it, a faint ring, and reflections strung through the middle of the frame.") this.text("bkcut.catalogue.lensFlare.description") else pkg.description
    "concat.light-leak" -> if (pkg.kind == "effect" && pkg.description == "Warm light spilling in at the edges of the frame, drifting and swelling slowly as on film that let the light in.") this.text("bkcut.catalogue.lightLeak.description") else pkg.description
    "concat.light-leak-flash" -> if (pkg.kind == "transition" && pkg.description == "Organic overexposed film burn flash bridging the cut.") this.text("bkcut.catalogue.lightLeakFlash.description") else pkg.description
    "concat.light-leak-transition" -> if (pkg.kind == "transition" && pkg.description == "A wash of warm light flares across the frame and the next shot is left behind it as it passes.") this.text("bkcut.catalogue.lightLeakTransition.description") else pkg.description
    "concat.linear-wipe" -> if (pkg.kind == "transition" && pkg.description == "A straight line crosses the frame and leaves the next shot behind it.") this.text("bkcut.catalogue.linearWipe.description") else pkg.description
    "concat.linen" -> if (pkg.kind == "filter" && pkg.description == "Whitewash's warm twin: the same soft matte with cream in the whites and a little gold in the middle. Interiors and morning light.") this.text("bkcut.catalogue.linen.description") else pkg.description
    "concat.lofi" -> if (pkg.kind == "audio" && pkg.description == "A small old speaker: no top end, and a grain to the sound.") this.text("bkcut.catalogue.lofi.description") else pkg.description
    "concat.loudness" -> if (pkg.kind == "audio" && pkg.description == "Brings the whole clip to one loudness, the way broadcast and the platforms expect.") this.text("bkcut.catalogue.loudness.description") else pkg.description
    "concat.luma-key" -> if (pkg.kind == "effect" && pkg.description == "Keys out the dark of the picture - fire, smoke or sparks shot on black - or, inverted, the light.") this.text("bkcut.catalogue.lumaKey.description") else pkg.description
    "concat.luma-wipe" -> if (pkg.kind == "transition" && pkg.description == "The next shot shows through the last one's brightest parts first and spreads into the shadows, or the other way round.") this.text("bkcut.catalogue.lumaWipe.description") else pkg.description
    "concat.luminous" -> if (pkg.kind == "filter" && pkg.description == "Faces brightened and evened: skin lifted, reds calmed, the balance neutral, the rest of the frame left where it was.") this.text("bkcut.catalogue.luminous.description") else pkg.description
    "concat.megaphone" -> if (pkg.kind == "audio" && pkg.description == "Harsh, mid-focused projection from a handheld megaphone.") this.text("bkcut.catalogue.megaphone.description") else pkg.description
    "concat.mint-haze" -> if (pkg.kind == "filter" && pkg.description == "Soft green through the midtones and whites, colour muted, a light matte. The trend look, gentle enough for a face.") this.text("bkcut.catalogue.mintHaze.description") else pkg.description
    "concat.mirror" -> if (pkg.kind == "effect" && pkg.description == "One half of the picture reflected onto the other, or one quarter into all four corners.") this.text("bkcut.catalogue.mirror.description") else pkg.description
    "concat.mono" -> if (pkg.kind == "filter" && pkg.description == "Black and white through a coloured filter: red darkens skies and lightens skin, green does the reverse. A little grain if you want it.") this.text("bkcut.catalogue.mono.description") else pkg.description
    "concat.moody" -> if (pkg.kind == "filter" && pkg.description == "Blacks crushed by a film toe, colour drained, bronze through the middle, cool in the shadows, the corners closing in.") this.text("bkcut.catalogue.moody.description") else pkg.description
    "concat.mosaic" -> if (pkg.kind == "transition" && pkg.description == "The last shot breaks into growing squares that turn over one by one to the next, then sharpen back into a picture.") this.text("bkcut.catalogue.mosaic.description") else pkg.description
    "concat.motion-blur" -> if (pkg.kind == "effect" && pkg.description == "A streak along a line, as if the camera panned.") this.text("bkcut.catalogue.motionBlur.description") else pkg.description
    "concat.natural" -> if (pkg.kind == "filter" && pkg.description == "A gentle, true-to-life lift: barely-there warmth, skin left alone.") this.text("bkcut.catalogue.natural.description") else pkg.description
    "concat.neon" -> if (pkg.kind == "filter" && pkg.description == "Magenta in the shadows, cyan in the highlights, hard contrast, colour turned up, and the lights themselves blooming. Night streets and signage.") this.text("bkcut.catalogue.neon.description") else pkg.description
    "concat.night" -> if (pkg.kind == "filter" && pkg.description == "Low light opened up: shadows lifted with the noise softened before it rises, whites held, the blue of the night kept.") this.text("bkcut.catalogue.night.description") else pkg.description
    "concat.noir" -> if (pkg.kind == "filter" && pkg.description == "Desaturated and heavy, with a cold cast into the shadows and the corners dimmed.") this.text("bkcut.catalogue.noir.description") else pkg.description
    "concat.old-film" -> if (pkg.kind == "effect" && pkg.description == "Film run through an old projector: faded warm colour, grain, dark corners, a frame that weaves and flickers, scratches and dust.") this.text("bkcut.catalogue.oldFilm.description") else pkg.description
    "concat.pink-fuzz" -> if (pkg.kind == "filter" && pkg.description == "Low contrast, pink and lavender in the light, and a soft bloom over it all. The dreamy one.") this.text("bkcut.catalogue.pinkFuzz.description") else pkg.description
    "concat.pitch" -> if (pkg.kind == "audio" && pkg.description == "Up or down by semitones, the length untouched.") this.text("bkcut.catalogue.pitch.description") else pkg.description
    "concat.pixelate" -> if (pkg.kind == "effect" && pkg.description == "Big square pixels.") this.text("bkcut.catalogue.pixelate.description") else pkg.description
    "concat.plate" -> if (pkg.kind == "audio" && pkg.description == "A studio plate: dense, bright and short.") this.text("bkcut.catalogue.plate.description") else pkg.description
    "concat.point-and-shoot" -> if (pkg.kind == "filter" && pkg.description == "The 2000s point-and-shoot: hard flash, whites blown, colour up, a cool cyan cast, over-sharpened with the sensor's noise.") this.text("bkcut.catalogue.pointAndShoot.description") else pkg.description
    "concat.posterize" -> if (pkg.kind == "effect" && pkg.description == "Flat bands of colour, like a screen print.") this.text("bkcut.catalogue.posterize.description") else pkg.description
    "concat.prism-shake" -> if (pkg.kind == "effect" && pkg.description == "Red, green and blue each shake on their own, so every edge fringes with colour as the frame trembles.") this.text("bkcut.catalogue.prismShake.description") else pkg.description
    "concat.push" -> if (pkg.kind == "transition" && pkg.description == "The next shot shoves the last one out of frame, both moving as one, with a streak of motion blur at full speed.") this.text("bkcut.catalogue.push.description") else pkg.description
    "concat.radio" -> if (pkg.kind == "audio" && pkg.description == "A small speaker on a long wave: narrow band, a little crunch.") this.text("bkcut.catalogue.radio.description") else pkg.description
    "concat.remove-black" -> if (pkg.kind == "effect" && pkg.description == "Takes out a black background - fire, sparks, smoke, light leaks or a logo shot on black - keeping its glow as see-through light, with no dark fringe, over whatever is beneath and in an export with transparency.") this.text("bkcut.catalogue.removeBlack.description") else pkg.description
    "concat.retro-70s" -> if (pkg.kind == "filter" && pkg.description == "A heavy warm fade with a yellowed, sun-bleached cast.") this.text("bkcut.catalogue.retro70s.description") else pkg.description
    "concat.retro-cartoon" -> if (pkg.kind == "filter" && pkg.description == "Flat bands of colour with inked edges, like a printed comic.") this.text("bkcut.catalogue.retroCartoon.description") else pkg.description
    "concat.rgb-flash" -> if (pkg.kind == "effect" && pkg.description == "Red, green and blue jump apart in a bright hit and snap back, again and again.") this.text("bkcut.catalogue.rgbFlash.description") else pkg.description
    "concat.rgb-split-wipe" -> if (pkg.kind == "transition" && pkg.description == "Red, green and blue tear apart through the cut, each switching shots at its own moment, and lock back together.") this.text("bkcut.catalogue.rgbSplitWipe.description") else pkg.description
    "concat.ripple" -> if (pkg.kind == "transition" && pkg.description == "Rings run out from the middle as if a stone hit water, and the next shot spreads out behind them.") this.text("bkcut.catalogue.ripple.description") else pkg.description
    "concat.robot" -> if (pkg.kind == "audio" && pkg.description == "A metallic, modulated voice.") this.text("bkcut.catalogue.robot.description") else pkg.description
    "concat.room" -> if (pkg.kind == "audio" && pkg.description == "The early reflections of a room.") this.text("bkcut.catalogue.room.description") else pkg.description
    "concat.rosy" -> if (pkg.kind == "filter" && pkg.description == "A soft pink lift into the highlights, flattering and warm.") this.text("bkcut.catalogue.rosy.description") else pkg.description
    "concat.saturation" -> if (pkg.kind == "effect" && pkg.description == "Richer or greyer colour, about each pixel's own brightness.") this.text("bkcut.catalogue.saturation.description") else pkg.description
    "concat.sci-fi" -> if (pkg.kind == "filter" && pkg.description == "A cool, sterile steel-and-teal grade, saturation held back.") this.text("bkcut.catalogue.sciFi.description") else pkg.description
    "concat.shake" -> if (pkg.kind == "effect" && pkg.description == "A camera that will not keep still: a handheld drift, a nervous jitter or a quake, with a turn and a smear of its own.") this.text("bkcut.catalogue.shake.description") else pkg.description
    "concat.shape-wipe" -> if (pkg.kind == "transition" && pkg.description == "The next shot shows through a circle, heart or star that grows from the centre until it covers the frame.") this.text("bkcut.catalogue.shapeWipe.description") else pkg.description
    "concat.sharpen" -> if (pkg.kind == "effect" && pkg.description == "Crisper edges.") this.text("bkcut.catalogue.sharpen.description") else pkg.description
    "concat.silver" -> if (pkg.kind == "filter" && pkg.description == "A cool, soft black and white with the shadows lifted, like a silver print.") this.text("bkcut.catalogue.silver.description") else pkg.description
    "concat.slide" -> if (pkg.kind == "transition" && pkg.description == "The next shot glides in over the last one and settles, casting a soft shadow on the shot it covers.") this.text("bkcut.catalogue.slide.description") else pkg.description
    "concat.soft-light" -> if (pkg.kind == "filter" && pkg.description == "A matte: blacks lifted, whites eased down, contrast low, and a soft bloom in the light with cream in it. Airy and flattering.") this.text("bkcut.catalogue.softLight.description") else pkg.description
    "concat.spin" -> if (pkg.kind == "transition" && pkg.description == "The frame whirls round, blurring as it turns, and the next shot spins out of the turn and comes to rest.") this.text("bkcut.catalogue.spin.description") else pkg.description
    "concat.split-screen" -> if (pkg.kind == "effect" && pkg.description == "The picture repeated in tiles: two side by side or stacked, three, four or nine, with a gap between them.") this.text("bkcut.catalogue.splitScreen.description") else pkg.description
    "concat.spooky" -> if (pkg.kind == "filter" && pkg.description == "Drained colour, a green-cyan cast, a hard toe, and a heavy vignette. For the season.") this.text("bkcut.catalogue.spooky.description") else pkg.description
    "concat.stadium" -> if (pkg.kind == "audio" && pkg.description == "Vast stadium echoes and reverberations across a massive arena.") this.text("bkcut.catalogue.stadium.description") else pkg.description
    "concat.strobe" -> if (pkg.kind == "effect" && pkg.description == "Flashes of light over and over at a steady speed, like a club light.") this.text("bkcut.catalogue.strobe.description") else pkg.description
    "concat.super-8" -> if (pkg.kind == "filter" && pkg.description == "Faded, warm and grainy: an old home movie run through a projector.") this.text("bkcut.catalogue.super8.description") else pkg.description
    "concat.sweet" -> if (pkg.kind == "audio" && pkg.description == "A brighter, lighter, closer voice. Pitch at 0 follows the amount.") this.text("bkcut.catalogue.sweet.description") else pkg.description
    "concat.swirl" -> if (pkg.kind == "transition" && pkg.description == "Both shots twist round the centre like water down a drain, and the next one untwists out of the whirl.") this.text("bkcut.catalogue.swirl.description") else pkg.description
    "concat.teal-orange" -> if (pkg.kind == "filter" && pkg.description == "Teal in the shadows, orange in the highlights, skin held as skin, a film curve over it. The blockbuster grade, and the most requested look there is.") this.text("bkcut.catalogue.tealOrange.description") else pkg.description
    "concat.telephone" -> if (pkg.kind == "audio" && pkg.description == "The narrow band of a phone line.") this.text("bkcut.catalogue.telephone.description") else pkg.description
    "concat.treble" -> if (pkg.kind == "audio" && pkg.description == "More sparkle.") this.text("bkcut.catalogue.treble.description") else pkg.description
    "concat.tropical" -> if (pkg.kind == "filter" && pkg.description == "Saturated and bright, the water pushed teal.") this.text("bkcut.catalogue.tropical.description") else pkg.description
    "concat.underwater" -> if (pkg.kind == "audio" && pkg.description == "Submerged beneath the surface with heavy low-pass filtering.") this.text("bkcut.catalogue.underwater.description") else pkg.description
    "concat.vaporwave" -> if (pkg.kind == "filter" && pkg.description == "Magenta and cyan pushed hard, a saturated retro-synth cast.") this.text("bkcut.catalogue.vaporwave.description") else pkg.description
    "concat.vhs" -> if (pkg.kind == "filter" && pkg.description == "Colour bleeding sideways, scan lines, softness, tape noise and too much saturation, with the slight vertical smear of a worn head.") this.text("bkcut.catalogue.vhs.description") else pkg.description
    "concat.vhs-tracking" -> if (pkg.kind == "effect" && pkg.description == "A worn tape playing back: the picture wobbles, a band of torn lines rolls down the frame, colours smear and the bottom edge frays.") this.text("bkcut.catalogue.vhsTracking.description") else pkg.description
    "concat.vibrance" -> if (pkg.kind == "filter" && pkg.description == "Richer colour where it is muted, without blowing out what is already strong.") this.text("bkcut.catalogue.vibrance.description") else pkg.description
    "concat.vignette" -> if (pkg.kind == "effect" && pkg.description == "Darkened corners that draw the eye to the middle.") this.text("bkcut.catalogue.vignette.description") else pkg.description
    "concat.vintage" -> if (pkg.kind == "filter" && pkg.description == "A seventies print: matte blacks and whites, colour faded, greens gone to yellow, a soft vignette.") this.text("bkcut.catalogue.vintage.description") else pkg.description
    "concat.vinyl" -> if (pkg.kind == "audio" && pkg.description == "Warm, vintage turntable character with band-limited sound.") this.text("bkcut.catalogue.vinyl.description") else pkg.description
    "concat.vivid" -> if (pkg.kind == "filter" && pkg.description == "Colour that sings and contrast that bites, with a little edge: the look that reads as a better camera. Skin is held back from the boost.") this.text("bkcut.catalogue.vivid.description") else pkg.description
    "concat.walnut" -> if (pkg.kind == "filter" && pkg.description == "The café look: warm brown through the middle, greens muted to olive, contrast eased. Cosy, and kind to wood and skin alike.") this.text("bkcut.catalogue.walnut.description") else pkg.description
    "concat.warm" -> if (pkg.kind == "filter" && pkg.description == "Shifts the picture towards candlelight.") this.text("bkcut.catalogue.warm.description") else pkg.description
    "concat.wet-street" -> if (pkg.kind == "filter" && pkg.description == "Cool, hazy and drained, with the wet reflections lifted and blooming. Street-level walks at the end of the day.") this.text("bkcut.catalogue.wetStreet.description") else pkg.description
    "concat.whip-pan" -> if (pkg.kind == "transition" && pkg.description == "The camera whips sideways so fast the frame smears, and lands on the next shot.") this.text("bkcut.catalogue.whipPan.description") else pkg.description
    "concat.whisper" -> if (pkg.kind == "audio" && pkg.description == "Airy, breathy tone with attenuated low end and enhanced presence.") this.text("bkcut.catalogue.whisper.description") else pkg.description
    "concat.white-balance" -> if (pkg.kind == "effect" && pkg.description == "The picture as if lit warmer or cooler, and turned towards magenta or green, as the eye adapts to the light.") this.text("bkcut.catalogue.whiteBalance.description") else pkg.description
    "concat.whitewash" -> if (pkg.kind == "filter" && pkg.description == "Bright and matte: whites soft and cool, blacks lifted well off the floor, colour quiet. The clean minimal look of a white room.") this.text("bkcut.catalogue.whitewash.description") else pkg.description
    "concat.window-seat" -> if (pkg.kind == "filter" && pkg.description == "Soft cinema: blacks lifted, the light blooming warm, shadows a touch cool, skin kept. The look of a story told in a window seat.") this.text("bkcut.catalogue.windowSeat.description") else pkg.description
    "concat.winter-cool" -> if (pkg.kind == "filter" && pkg.description == "Desaturated and blue, the blacks lifted to a matte wintry haze.") this.text("bkcut.catalogue.winterCool.description") else pkg.description
    "concat.zoom-blur" -> if (pkg.kind == "effect" && pkg.description == "A rush towards a point, as if the lens zoomed during the shot.") this.text("bkcut.catalogue.zoomBlur.description") else pkg.description
    "concat.zoom-blur-transition" -> if (pkg.kind == "transition" && pkg.description == "The camera lunges into the last shot in a rush of streaks, and the next one rushes back out to meet it.") this.text("bkcut.catalogue.zoomBlurTransition.description") else pkg.description
    "concat.zoom-pulse" -> if (pkg.kind == "effect" && pkg.description == "The picture punches in on every beat of a tempo and eases back out, streaked by the speed of the zoom.") this.text("bkcut.catalogue.zoomPulse.description") else pkg.description
    "concat.zoom-transition" -> if (pkg.kind == "transition" && pkg.description == "One unbroken push of the camera: into the last shot and on out of it into the next, streaked by the speed.") this.text("bkcut.catalogue.zoomTransition.description") else pkg.description
    else -> pkg.description
}

fun MobileLocale.catalogueParameterLabel(pkg: PackageInfo?, param: ParamInfo): String {
    if (pkg == null) return param.label
    return when (pkg.id) {
        "concat.adjust" -> when (param.key) {
            "temperature" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Temperature") this.text("bkcut.catalogue.shared.param.colorTemperature") else param.label
            "tint" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Tint") this.text("bkcut.catalogue.shared.param.whiteBalanceTint") else param.label
            "saturation" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Saturation") this.text("bkcut.catalogue.shared.param.saturation") else param.label
            "exposure" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Exposure") this.text("bkcut.catalogue.shared.param.exposure") else param.label
            "brightness" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            "highlights" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Highlights") this.text("bkcut.catalogue.adjust.param.highlights") else param.label
            "shadows" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Shadows") this.text("bkcut.catalogue.adjust.param.shadows") else param.label
            "whites" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Whites") this.text("bkcut.catalogue.adjust.param.whites") else param.label
            "blacks" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Blacks") this.text("bkcut.catalogue.adjust.param.blacks") else param.label
            "sharpen" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Sharpen") this.text("bkcut.catalogue.adjust.param.sharpen") else param.label
            "fade" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Fade") this.text("bkcut.catalogue.shared.param.colorFade") else param.label
            "vignette" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Vignette") this.text("bkcut.catalogue.adjust.param.vignette") else param.label
            "lift" -> if (pkg.kind == "filter" && param.type == "wheel" && param.label == "Lift") this.text("bkcut.catalogue.shared.param.colorLift") else param.label
            "gamma" -> if (pkg.kind == "filter" && param.type == "wheel" && param.label == "Gamma") this.text("bkcut.catalogue.shared.param.colorGamma") else param.label
            "gain" -> if (pkg.kind == "filter" && param.type == "wheel" && param.label == "Gain") this.text("bkcut.catalogue.shared.param.colorGain") else param.label
            "luma" -> if (pkg.kind == "filter" && param.type == "curve" && param.label == "Luma") this.text("bkcut.catalogue.shared.param.curveLuma") else param.label
            "red" -> if (pkg.kind == "filter" && param.type == "curve" && param.label == "Red") this.text("bkcut.catalogue.shared.param.curveRed") else param.label
            "green" -> if (pkg.kind == "filter" && param.type == "curve" && param.label == "Green") this.text("bkcut.catalogue.shared.param.curveGreen") else param.label
            "blue" -> if (pkg.kind == "filter" && param.type == "curve" && param.label == "Blue") this.text("bkcut.catalogue.shared.param.curveBlue") else param.label
            else -> param.label
        }
        "concat.after-hours" -> when (param.key) {
            "depth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Depth") this.text("bkcut.catalogue.shared.param.tonalDepth") else param.label
            "grain" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Grain") this.text("bkcut.catalogue.shared.param.filmGrain") else param.label
            else -> param.label
        }
        "concat.aquamarine" -> when (param.key) {
            "water" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Water") this.text("bkcut.catalogue.aquamarine.param.water") else param.label
            "brightness" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            else -> param.label
        }
        "concat.bass" -> when (param.key) {
            "gain" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Gain") this.text("bkcut.catalogue.shared.param.audioGain") else param.label
            else -> param.label
        }
        "concat.beat-pulse" -> when (param.key) {
            "bpm" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Tempo") this.text("beats.tempoLabel") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            "length" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Hit Length") this.text("bkcut.catalogue.shared.param.beatHitLength") else param.label
            else -> param.label
        }
        "concat.beat-shake" -> when (param.key) {
            "bpm" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Tempo") this.text("beats.tempoLabel") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("motion.amount") else param.label
            "length" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Hit Length") this.text("bkcut.catalogue.shared.param.beatHitLength") else param.label
            "punch" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Zoom Punch") this.text("bkcut.catalogue.shared.param.zoomPunch") else param.label
            "blur" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Motion Blur") this.text("bkcut.catalogue.shared.param.motionBlur") else param.label
            else -> param.label
        }
        "concat.blinds" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.blinds.param.direction") else param.label
            "count" -> if (pkg.kind == "transition" && param.type == "int" && param.label == "Strips") this.text("bkcut.catalogue.blinds.param.count") else param.label
            else -> param.label
        }
        "concat.bloom-pulse" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            else -> param.label
        }
        "concat.blur-dissolve" -> when (param.key) {
            "strength" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.blur-frame" -> when (param.key) {
            "size" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Picture Size") this.text("bkcut.catalogue.blurFrame.param.size") else param.label
            "blur" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Blur") this.text("shapePanel.blur") else param.label
            "shade" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Darken Background") this.text("bkcut.catalogue.blurFrame.param.shade") else param.label
            else -> param.label
        }
        "concat.blush" -> when (param.key) {
            "glow" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Glow") this.text("bkcut.catalogue.blush.param.glow") else param.label
            "softness" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            else -> param.label
        }
        "concat.bright" -> when (param.key) {
            "gain" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Gain") this.text("bkcut.catalogue.shared.param.audioGain") else param.label
            else -> param.label
        }
        "concat.bronze" -> when (param.key) {
            "tone" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Tone") this.text("bkcut.catalogue.bronze.param.tone") else param.label
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            else -> param.label
        }
        "concat.cathedral" -> when (param.key) {
            "size" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.chipmunk" -> when (param.key) {
            "pitch" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Pitch") this.text("bkcut.catalogue.shared.param.audioPitch") else param.label
            else -> param.label
        }
        "concat.chroma-key" -> when (param.key) {
            "color" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Key colour") this.text("bkcut.catalogue.chromaKey.param.color") else param.label
            "strength" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            "shadows" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Shadows") this.text("bkcut.catalogue.chromaKey.param.shadows") else param.label
            "balance" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Balance") this.text("bkcut.catalogue.chromaKey.param.balance") else param.label
            "clip_black" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Clip black") this.text("bkcut.catalogue.chromaKey.param.clipBlack") else param.label
            "clip_white" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Clip white") this.text("bkcut.catalogue.chromaKey.param.clipWhite") else param.label
            "grow" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Shrink / grow") this.text("bkcut.catalogue.chromaKey.param.grow") else param.label
            "feather" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Edge softness") this.text("bkcut.catalogue.chromaKey.param.feather") else param.label
            "spill" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Spill") this.text("bkcut.catalogue.chromaKey.param.spill") else param.label
            "restore" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Keep brightness") this.text("bkcut.catalogue.chromaKey.param.restore") else param.label
            "view" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "View") this.text("titleBar.view") else param.label
            else -> param.label
        }
        "concat.chromatic-aberration" -> when (param.key) {
            "shift" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Shift") this.text("bkcut.catalogue.chromaticAberration.param.shift") else param.label
            else -> param.label
        }
        "concat.city-lights" -> when (param.key) {
            "lights" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Lights") this.text("bkcut.catalogue.cityLights.param.lights") else param.label
            "depth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Depth") this.text("bkcut.catalogue.shared.param.tonalDepth") else param.label
            else -> param.label
        }
        "concat.clean" -> when (param.key) {
            "amount" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.cloudless-sky" -> when (param.key) {
            "sky" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Sky") this.text("bkcut.catalogue.cloudlessSky.param.sky") else param.label
            "greens" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Greens") this.text("bkcut.catalogue.cloudlessSky.param.greens") else param.label
            else -> param.label
        }
        "concat.color-wheels" -> when (param.key) {
            "lift" -> if (pkg.kind == "effect" && param.type == "wheel" && param.label == "Lift") this.text("bkcut.catalogue.shared.param.colorLift") else param.label
            "gamma" -> if (pkg.kind == "effect" && param.type == "wheel" && param.label == "Gamma") this.text("bkcut.catalogue.shared.param.colorGamma") else param.label
            "gain" -> if (pkg.kind == "effect" && param.type == "wheel" && param.label == "Gain") this.text("bkcut.catalogue.shared.param.colorGain") else param.label
            else -> param.label
        }
        "concat.contrast" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            else -> param.label
        }
        "concat.contrast-pop" -> when (param.key) {
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            else -> param.label
        }
        "concat.cool" -> when (param.key) {
            "temperature" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Temperature") this.text("bkcut.catalogue.shared.param.colorTemperature") else param.label
            else -> param.label
        }
        "concat.cool-blue" -> when (param.key) {
            "chill" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Chill") this.text("bkcut.catalogue.shared.param.colorChill") else param.label
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            else -> param.label
        }
        "concat.corona" -> when (param.key) {
            "threshold" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Threshold") this.text("bkcut.catalogue.shared.param.lumaThreshold") else param.label
            "radius" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Radius") this.text("bkcut.catalogue.shared.param.blurRadius") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "cool" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Coolness") this.text("bkcut.catalogue.corona.param.cool") else param.label
            else -> param.label
        }
        "concat.curves" -> when (param.key) {
            "luma" -> if (pkg.kind == "effect" && param.type == "curve" && param.label == "Luma") this.text("bkcut.catalogue.shared.param.curveLuma") else param.label
            "red" -> if (pkg.kind == "effect" && param.type == "curve" && param.label == "Red") this.text("bkcut.catalogue.shared.param.curveRed") else param.label
            "green" -> if (pkg.kind == "effect" && param.type == "curve" && param.label == "Green") this.text("bkcut.catalogue.shared.param.curveGreen") else param.label
            "blue" -> if (pkg.kind == "effect" && param.type == "curve" && param.label == "Blue") this.text("bkcut.catalogue.shared.param.curveBlue") else param.label
            else -> param.label
        }
        "concat.deep" -> when (param.key) {
            "pitch" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Pitch") this.text("bkcut.catalogue.shared.param.audioPitch") else param.label
            "body" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Body") this.text("bkcut.catalogue.deep.param.body") else param.label
            else -> param.label
        }
        "concat.denoise" -> when (param.key) {
            "strength" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.distorted" -> when (param.key) {
            "drive" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Drive") this.text("bkcut.catalogue.distorted.param.drive") else param.label
            else -> param.label
        }
        "concat.doors" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.doors.param.direction") else param.label
            else -> param.label
        }
        "concat.duotone" -> when (param.key) {
            "shadows" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Shadows") this.text("bkcut.catalogue.duotone.param.shadows") else param.label
            "highlights" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Highlights") this.text("bkcut.catalogue.duotone.param.highlights") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.echo" -> when (param.key) {
            "delay" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Delay") this.text("bkcut.catalogue.echo.param.delay") else param.label
            "decay" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Decay") this.text("bkcut.catalogue.echo.param.decay") else param.label
            else -> param.label
        }
        "concat.enhance-voice" -> when (param.key) {
            "amount" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.exposure" -> when (param.key) {
            "stops" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Exposure") this.text("bkcut.catalogue.shared.param.exposure") else param.label
            else -> param.label
        }
        "concat.falling-dust" -> when (param.key) {
            "dust" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Dust") this.text("bkcut.catalogue.fallingDust.param.dust") else param.label
            "leak" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Light leak") this.text("bkcut.catalogue.fallingDust.param.leak") else param.label
            else -> param.label
        }
        "concat.film" -> when (param.key) {
            "grain" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Grain") this.text("bkcut.catalogue.shared.param.filmGrain") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.film-burn" -> when (param.key) {
            "heat" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Heat") this.text("bkcut.catalogue.filmBurn.param.heat") else param.label
            else -> param.label
        }
        "concat.film-grain" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.fisheye" -> when (param.key) {
            "strength" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.flash" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            "length" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Length") this.text("motion.length") else param.label
            "colour" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Colour") this.text("common.color") else param.label
            else -> param.label
        }
        "concat.flash-transition" -> when (param.key) {
            "colour" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Colour") this.text("common.color") else param.label
            "strength" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            else -> param.label
        }
        "concat.flicker" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            else -> param.label
        }
        "concat.fresh" -> when (param.key) {
            "pop" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Pop") this.text("bkcut.catalogue.fresh.param.pop") else param.label
            "brightness" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            else -> param.label
        }
        "concat.gaussian-blur" -> when (param.key) {
            "radius" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Radius") this.text("bkcut.catalogue.shared.param.blurRadius") else param.label
            else -> param.label
        }
        "concat.glitch" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "split" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Colour Split") this.text("bkcut.catalogue.glitch.param.split") else param.label
            else -> param.label
        }
        "concat.glitch-transition" -> when (param.key) {
            "amount" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.glitch-warp" -> when (param.key) {
            "amount" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.glow" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.golden-hour" -> when (param.key) {
            "glow" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Glow") this.text("bkcut.catalogue.goldenHour.param.glow") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.goldenHour.param.warmth") else param.label
            else -> param.label
        }
        "concat.halation" -> when (param.key) {
            "threshold" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Threshold") this.text("bkcut.catalogue.shared.param.lumaThreshold") else param.label
            "radius" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Radius") this.text("bkcut.catalogue.shared.param.blurRadius") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "tint" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Tint") this.text("bkcut.catalogue.halation.param.tint") else param.label
            else -> param.label
        }
        "concat.halftone" -> when (param.key) {
            "size" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Dot size") this.text("bkcut.catalogue.halftone.param.size") else param.label
            else -> param.label
        }
        "concat.hall" -> when (param.key) {
            "size" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.impact" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("motion.amount") else param.label
            "length" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Length") this.text("motion.length") else param.label
            "punch" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Zoom Punch") this.text("bkcut.catalogue.shared.param.zoomPunch") else param.label
            "direction" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.impact.param.direction") else param.label
            "blur" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Motion Blur") this.text("bkcut.catalogue.shared.param.motionBlur") else param.label
            else -> param.label
        }
        "concat.indie" -> when (param.key) {
            "amount" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.instant-print" -> when (param.key) {
            "fade" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Fade") this.text("bkcut.catalogue.shared.param.colorFade") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.iris" -> when (param.key) {
            "softness" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            else -> param.label
        }
        "concat.kaleidoscope" -> when (param.key) {
            "pieces" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Slices") this.text("bkcut.catalogue.kaleidoscope.param.pieces") else param.label
            "spin" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Turn Speed") this.text("bkcut.catalogue.kaleidoscope.param.spin") else param.label
            "zoom" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Zoom") this.text("bkcut.catalogue.kaleidoscope.param.zoom") else param.label
            else -> param.label
        }
        "concat.lens-flare" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            "x" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Light X") this.text("bkcut.catalogue.lensFlare.param.x") else param.label
            "y" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Light Y") this.text("bkcut.catalogue.lensFlare.param.y") else param.label
            "warmth" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.light-leak" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "colour" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "Colour") this.text("common.color") else param.label
            else -> param.label
        }
        "concat.light-leak-flash" -> when (param.key) {
            "strength" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.light-leak-transition" -> when (param.key) {
            "warmth" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.linear-wipe" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.shared.param.travelDirection") else param.label
            "softness" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            else -> param.label
        }
        "concat.linen" -> when (param.key) {
            "matte" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Matte") this.text("bkcut.catalogue.shared.param.photoMatte") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.lofi" -> when (param.key) {
            "bits" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Bits") this.text("bkcut.catalogue.lofi.param.bits") else param.label
            else -> param.label
        }
        "concat.loudness" -> when (param.key) {
            "target" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Target") this.text("bkcut.catalogue.loudness.param.target") else param.label
            else -> param.label
        }
        "concat.luma-key" -> when (param.key) {
            "threshold" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Threshold") this.text("bkcut.catalogue.shared.param.lumaThreshold") else param.label
            "softness" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            "invert" -> if (pkg.kind == "effect" && param.type == "bool" && param.label == "Invert") this.text("mask.invert") else param.label
            else -> param.label
        }
        "concat.luma-wipe" -> when (param.key) {
            "order" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Order") this.text("bkcut.catalogue.lumaWipe.param.order") else param.label
            "softness" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            else -> param.label
        }
        "concat.luminous" -> when (param.key) {
            "brighten" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Brighten") this.text("bkcut.catalogue.luminous.param.brighten") else param.label
            "even" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Even") this.text("bkcut.catalogue.luminous.param.even") else param.label
            else -> param.label
        }
        "concat.megaphone" -> when (param.key) {
            "drive" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Drive") this.text("bkcut.catalogue.shared.param.audioMidDrive") else param.label
            else -> param.label
        }
        "concat.mint-haze" -> when (param.key) {
            "amount" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.mirror" -> when (param.key) {
            "mode" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "Mirror") this.text("mask.mirror") else param.label
            else -> param.label
        }
        "concat.mono" -> when (param.key) {
            "colour" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Colour filter") this.text("bkcut.catalogue.mono.param.colour") else param.label
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            "grain" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Grain") this.text("bkcut.catalogue.shared.param.filmGrain") else param.label
            else -> param.label
        }
        "concat.moody" -> when (param.key) {
            "depth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Depth") this.text("bkcut.catalogue.shared.param.tonalDepth") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.mosaic" -> when (param.key) {
            "size" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Tile Size") this.text("bkcut.catalogue.mosaic.param.size") else param.label
            else -> param.label
        }
        "concat.motion-blur" -> when (param.key) {
            "length" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Length") this.text("shapePanel.length") else param.label
            "angle" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Angle") this.text("shapePanel.angle") else param.label
            else -> param.label
        }
        "concat.neon" -> when (param.key) {
            "glow" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Glow") this.text("bkcut.catalogue.neon.param.glow") else param.label
            "punch" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Punch") this.text("bkcut.catalogue.shared.param.colorPunch") else param.label
            else -> param.label
        }
        "concat.night" -> when (param.key) {
            "lift" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Lift") this.text("bkcut.catalogue.night.param.lift") else param.label
            "clarity" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Clarity") this.text("bkcut.catalogue.night.param.clarity") else param.label
            else -> param.label
        }
        "concat.old-film" -> when (param.key) {
            "age" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Age") this.text("bkcut.catalogue.shared.param.filmAge") else param.label
            "scratches" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Scratches and Dust") this.text("bkcut.catalogue.oldFilm.param.scratches") else param.label
            "grain" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Grain") this.text("bkcut.catalogue.shared.param.filmGrain") else param.label
            else -> param.label
        }
        "concat.pink-fuzz" -> when (param.key) {
            "haze" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Haze") this.text("bkcut.catalogue.shared.param.colorHaze") else param.label
            "blush" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Blush") this.text("bkcut.catalogue.pinkFuzz.param.blush") else param.label
            else -> param.label
        }
        "concat.pitch" -> when (param.key) {
            "semitones" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Semitones") this.text("bkcut.catalogue.pitch.param.semitones") else param.label
            else -> param.label
        }
        "concat.pixelate" -> when (param.key) {
            "size" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.plate" -> when (param.key) {
            "size" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.point-and-shoot" -> when (param.key) {
            "flash" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Flash") this.text("bkcut.catalogue.pointAndShoot.param.flash") else param.label
            "noise" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Noise") this.text("bkcut.catalogue.shared.param.imageNoise") else param.label
            else -> param.label
        }
        "concat.posterize" -> when (param.key) {
            "levels" -> if (pkg.kind == "effect" && param.type == "int" && param.label == "Levels") this.text("bkcut.catalogue.shared.param.posterizationLevels") else param.label
            else -> param.label
        }
        "concat.prism-shake" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("motion.amount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "split" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Split") this.text("bkcut.catalogue.shared.param.rgbSplit") else param.label
            else -> param.label
        }
        "concat.push" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.shared.param.travelDirection") else param.label
            else -> param.label
        }
        "concat.radio" -> when (param.key) {
            "noise" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Noise") this.text("bkcut.catalogue.radio.param.noise") else param.label
            else -> param.label
        }
        "concat.remove-black" -> when (param.key) {
            "threshold" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Black level") this.text("bkcut.catalogue.removeBlack.param.threshold") else param.label
            "strength" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.retro-cartoon" -> when (param.key) {
            "levels" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Levels") this.text("bkcut.catalogue.shared.param.posterizationLevels") else param.label
            "ink" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Ink") this.text("bkcut.catalogue.retroCartoon.param.ink") else param.label
            else -> param.label
        }
        "concat.rgb-flash" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "split" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Split") this.text("bkcut.catalogue.shared.param.rgbSplit") else param.label
            else -> param.label
        }
        "concat.rgb-split-wipe" -> when (param.key) {
            "spread" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Spread") this.text("bkcut.catalogue.rgbSplitWipe.param.spread") else param.label
            else -> param.label
        }
        "concat.ripple" -> when (param.key) {
            "strength" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.robot" -> when (param.key) {
            "depth" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Depth") this.text("bkcut.catalogue.robot.param.depth") else param.label
            else -> param.label
        }
        "concat.room" -> when (param.key) {
            "size" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.saturation" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Saturation") this.text("bkcut.catalogue.shared.param.saturation") else param.label
            else -> param.label
        }
        "concat.shake" -> when (param.key) {
            "style" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "Style") this.text("shapePanel.style") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("motion.amount") else param.label
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "rotation" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Rotation") this.text("common.rotation") else param.label
            "blur" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Motion Blur") this.text("bkcut.catalogue.shared.param.motionBlur") else param.label
            else -> param.label
        }
        "concat.shape-wipe" -> when (param.key) {
            "shape" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Shape") this.text("shapePanel.shape") else param.label
            "softness" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Softness") this.text("clipInspector.softness") else param.label
            else -> param.label
        }
        "concat.sharpen" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.slide" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.shared.param.travelDirection") else param.label
            else -> param.label
        }
        "concat.soft-light" -> when (param.key) {
            "lift" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Lift") this.text("bkcut.catalogue.softLight.param.lift") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.spin" -> when (param.key) {
            "turns" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Turns") this.text("bkcut.catalogue.spin.param.turns") else param.label
            else -> param.label
        }
        "concat.split-screen" -> when (param.key) {
            "tiles" -> if (pkg.kind == "effect" && param.type == "enum" && param.label == "Tiles") this.text("bkcut.catalogue.splitScreen.param.tiles") else param.label
            "gap" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Gap") this.text("bkcut.catalogue.splitScreen.param.gap") else param.label
            "colour" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Gap Colour") this.text("bkcut.catalogue.splitScreen.param.colour") else param.label
            else -> param.label
        }
        "concat.spooky" -> when (param.key) {
            "dread" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Dread") this.text("bkcut.catalogue.spooky.param.dread") else param.label
            else -> param.label
        }
        "concat.stadium" -> when (param.key) {
            "size" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Size") this.text("common.size") else param.label
            else -> param.label
        }
        "concat.strobe" -> when (param.key) {
            "speed" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Brightness") this.text("bkcut.catalogue.shared.param.imageBrightness") else param.label
            "colour" -> if (pkg.kind == "effect" && param.type == "color" && param.label == "Colour") this.text("common.color") else param.label
            else -> param.label
        }
        "concat.sweet" -> when (param.key) {
            "amount" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "pitch" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Pitch") this.text("bkcut.catalogue.shared.param.audioPitch") else param.label
            else -> param.label
        }
        "concat.swirl" -> when (param.key) {
            "twist" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Twist") this.text("bkcut.catalogue.swirl.param.twist") else param.label
            else -> param.label
        }
        "concat.teal-orange" -> when (param.key) {
            "amount" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "contrast" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Contrast") this.text("bkcut.catalogue.shared.param.imageContrast") else param.label
            "skin" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Protect skin") this.text("bkcut.catalogue.tealOrange.param.skin") else param.label
            else -> param.label
        }
        "concat.telephone" -> when (param.key) {
            "drive" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Drive") this.text("bkcut.catalogue.shared.param.audioMidDrive") else param.label
            else -> param.label
        }
        "concat.treble" -> when (param.key) {
            "gain" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Gain") this.text("bkcut.catalogue.shared.param.audioGain") else param.label
            else -> param.label
        }
        "concat.underwater" -> when (param.key) {
            "depth" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Depth") this.text("bkcut.catalogue.underwater.param.depth") else param.label
            else -> param.label
        }
        "concat.vhs" -> when (param.key) {
            "bleed" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Bleed") this.text("bkcut.catalogue.vhs.param.bleed") else param.label
            "lines" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Lines") this.text("bkcut.catalogue.vhs.param.lines") else param.label
            else -> param.label
        }
        "concat.vhs-tracking" -> when (param.key) {
            "wear" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Wear") this.text("bkcut.catalogue.vhsTracking.param.wear") else param.label
            "tracking" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Rolling Band") this.text("bkcut.catalogue.vhsTracking.param.tracking") else param.label
            "noise" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Noise") this.text("bkcut.catalogue.shared.param.imageNoise") else param.label
            else -> param.label
        }
        "concat.vibrance" -> when (param.key) {
            "amount" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            else -> param.label
        }
        "concat.vignette" -> when (param.key) {
            "strength" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.vintage" -> when (param.key) {
            "age" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Age") this.text("bkcut.catalogue.shared.param.filmAge") else param.label
            "tint" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Tint") this.text("bkcut.catalogue.vintage.param.tint") else param.label
            else -> param.label
        }
        "concat.vinyl" -> when (param.key) {
            "warmth" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.vinyl.param.warmth") else param.label
            else -> param.label
        }
        "concat.vivid" -> when (param.key) {
            "colour" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Colour") this.text("common.color") else param.label
            "punch" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Punch") this.text("bkcut.catalogue.shared.param.colorPunch") else param.label
            else -> param.label
        }
        "concat.walnut" -> when (param.key) {
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            "soften" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Soften") this.text("bkcut.catalogue.walnut.param.soften") else param.label
            else -> param.label
        }
        "concat.warm" -> when (param.key) {
            "temperature" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Temperature") this.text("bkcut.catalogue.shared.param.colorTemperature") else param.label
            else -> param.label
        }
        "concat.wet-street" -> when (param.key) {
            "haze" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Haze") this.text("bkcut.catalogue.shared.param.colorHaze") else param.label
            "chill" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Chill") this.text("bkcut.catalogue.shared.param.colorChill") else param.label
            else -> param.label
        }
        "concat.whip-pan" -> when (param.key) {
            "speed" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Speed") this.text("common.speed") else param.label
            else -> param.label
        }
        "concat.whisper" -> when (param.key) {
            "air" -> if (pkg.kind == "audio" && param.type == "float" && param.label == "Air") this.text("bkcut.catalogue.whisper.param.air") else param.label
            else -> param.label
        }
        "concat.white-balance" -> when (param.key) {
            "temperature" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Temperature") this.text("bkcut.catalogue.shared.param.colorTemperature") else param.label
            "tint" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Tint") this.text("bkcut.catalogue.shared.param.whiteBalanceTint") else param.label
            else -> param.label
        }
        "concat.whitewash" -> when (param.key) {
            "matte" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Matte") this.text("bkcut.catalogue.shared.param.photoMatte") else param.label
            "cool" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Cool") this.text("bkcut.catalogue.whitewash.param.cool") else param.label
            else -> param.label
        }
        "concat.window-seat" -> when (param.key) {
            "haze" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Haze") this.text("bkcut.catalogue.shared.param.colorHaze") else param.label
            "warmth" -> if (pkg.kind == "filter" && param.type == "float" && param.label == "Warmth") this.text("bkcut.catalogue.shared.param.colorWarmth") else param.label
            else -> param.label
        }
        "concat.zoom-blur" -> when (param.key) {
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Amount") this.text("bkcut.catalogue.shared.param.effectAmount") else param.label
            "x" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Centre X") this.text("bkcut.catalogue.zoomBlur.param.x") else param.label
            "y" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Centre Y") this.text("bkcut.catalogue.zoomBlur.param.y") else param.label
            else -> param.label
        }
        "concat.zoom-blur-transition" -> when (param.key) {
            "strength" -> if (pkg.kind == "transition" && param.type == "float" && param.label == "Strength") this.text("clipInspector.strength") else param.label
            else -> param.label
        }
        "concat.zoom-pulse" -> when (param.key) {
            "bpm" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Tempo") this.text("beats.tempoLabel") else param.label
            "amount" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Zoom") this.text("bkcut.catalogue.zoomPulse.param.amount") else param.label
            "blur" -> if (pkg.kind == "effect" && param.type == "float" && param.label == "Motion Blur") this.text("bkcut.catalogue.shared.param.motionBlur") else param.label
            else -> param.label
        }
        "concat.zoom-transition" -> when (param.key) {
            "direction" -> if (pkg.kind == "transition" && param.type == "enum" && param.label == "Direction") this.text("bkcut.catalogue.zoomTransition.param.direction") else param.label
            else -> param.label
        }
        else -> param.label
    }
}

fun MobileLocale.catalogueOptionLabel(pkg: PackageInfo?, param: ParamInfo, index: Int): String {
    val source = param.labels.getOrNull(index) ?: param.values.getOrNull(index)?.toString().orEmpty()
    val value = param.values.getOrNull(index) ?: return source
    if (pkg == null || param.type != "enum") return source
    return when (pkg.id) {
        "concat.blinds" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Across") this.text("bkcut.catalogue.blinds.param.direction.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Down") this.text("bkcut.catalogue.blinds.param.direction.v1") else source
                else -> source
            }
            else -> source
        }
        "concat.chroma-key" -> when (param.key) {
            "view" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Result") this.text("bkcut.catalogue.chromaKey.param.view.v0") else source
                1.0 -> if (pkg.kind == "effect" && source == "Matte") this.text("bkcut.catalogue.chromaKey.param.view.v1") else source
                2.0 -> if (pkg.kind == "effect" && source == "Status") this.text("bkcut.catalogue.chromaKey.param.view.v2") else source
                else -> source
            }
            else -> source
        }
        "concat.doors" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Open Sideways") this.text("bkcut.catalogue.doors.param.direction.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Open Up and Down") this.text("bkcut.catalogue.doors.param.direction.v1") else source
                2.0 -> if (pkg.kind == "transition" && source == "Close Sideways") this.text("bkcut.catalogue.doors.param.direction.v2") else source
                3.0 -> if (pkg.kind == "transition" && source == "Close Up and Down") this.text("bkcut.catalogue.doors.param.direction.v3") else source
                else -> source
            }
            else -> source
        }
        "concat.flash-transition" -> when (param.key) {
            "colour" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "White") this.text("bkcut.catalogue.flashTransition.param.colour.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Warm") this.text("bkcut.catalogue.flashTransition.param.colour.v1") else source
                2.0 -> if (pkg.kind == "transition" && source == "Cool") this.text("bkcut.catalogue.flashTransition.param.colour.v2") else source
                else -> source
            }
            else -> source
        }
        "concat.impact" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Any") this.text("bkcut.catalogue.impact.param.direction.v0") else source
                1.0 -> if (pkg.kind == "effect" && source == "Sideways") this.text("bkcut.catalogue.impact.param.direction.v1") else source
                2.0 -> if (pkg.kind == "effect" && source == "Up and Down") this.text("bkcut.catalogue.impact.param.direction.v2") else source
                else -> source
            }
            else -> source
        }
        "concat.light-leak" -> when (param.key) {
            "colour" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Amber") this.text("settings.amber") else source
                1.0 -> if (pkg.kind == "effect" && source == "Rose") this.text("settings.rose") else source
                2.0 -> if (pkg.kind == "effect" && source == "Gold") this.text("bkcut.catalogue.lightLeak.param.colour.v2") else source
                3.0 -> if (pkg.kind == "effect" && source == "Teal") this.text("bkcut.catalogue.lightLeak.param.colour.v3") else source
                else -> source
            }
            else -> source
        }
        "concat.linear-wipe" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Left to Right") this.text("bkcut.catalogue.linearWipe.param.direction.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Right to Left") this.text("bkcut.catalogue.linearWipe.param.direction.v1") else source
                2.0 -> if (pkg.kind == "transition" && source == "Top to Bottom") this.text("bkcut.catalogue.linearWipe.param.direction.v2") else source
                3.0 -> if (pkg.kind == "transition" && source == "Bottom to Top") this.text("bkcut.catalogue.linearWipe.param.direction.v3") else source
                else -> source
            }
            else -> source
        }
        "concat.luma-wipe" -> when (param.key) {
            "order" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Bright First") this.text("bkcut.catalogue.lumaWipe.param.order.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Dark First") this.text("bkcut.catalogue.lumaWipe.param.order.v1") else source
                else -> source
            }
            else -> source
        }
        "concat.mirror" -> when (param.key) {
            "mode" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Left onto Right") this.text("bkcut.catalogue.mirror.param.mode.v0") else source
                1.0 -> if (pkg.kind == "effect" && source == "Right onto Left") this.text("bkcut.catalogue.mirror.param.mode.v1") else source
                2.0 -> if (pkg.kind == "effect" && source == "Top onto Bottom") this.text("bkcut.catalogue.mirror.param.mode.v2") else source
                3.0 -> if (pkg.kind == "effect" && source == "Bottom onto Top") this.text("bkcut.catalogue.mirror.param.mode.v3") else source
                4.0 -> if (pkg.kind == "effect" && source == "Four Ways") this.text("bkcut.catalogue.mirror.param.mode.v4") else source
                else -> source
            }
            else -> source
        }
        "concat.push" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Left") this.text("common.left") else source
                1.0 -> if (pkg.kind == "transition" && source == "Right") this.text("common.right") else source
                2.0 -> if (pkg.kind == "transition" && source == "Up") this.text("bkcut.catalogue.shared.option.travelUp") else source
                3.0 -> if (pkg.kind == "transition" && source == "Down") this.text("bkcut.catalogue.shared.option.travelDown") else source
                else -> source
            }
            else -> source
        }
        "concat.shake" -> when (param.key) {
            "style" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Handheld") this.text("bkcut.catalogue.shake.param.style.v0") else source
                1.0 -> if (pkg.kind == "effect" && source == "Jitter") this.text("motion.jitter") else source
                2.0 -> if (pkg.kind == "effect" && source == "Quake") this.text("bkcut.catalogue.shake.param.style.v2") else source
                else -> source
            }
            else -> source
        }
        "concat.shape-wipe" -> when (param.key) {
            "shape" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Circle") this.text("mediaPane.shapeCircle") else source
                1.0 -> if (pkg.kind == "transition" && source == "Heart") this.text("mediaPane.shapeHeart") else source
                2.0 -> if (pkg.kind == "transition" && source == "Star") this.text("mediaPane.shapeStar") else source
                else -> source
            }
            else -> source
        }
        "concat.slide" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "Left") this.text("common.left") else source
                1.0 -> if (pkg.kind == "transition" && source == "Right") this.text("common.right") else source
                2.0 -> if (pkg.kind == "transition" && source == "Up") this.text("bkcut.catalogue.shared.option.travelUp") else source
                3.0 -> if (pkg.kind == "transition" && source == "Down") this.text("bkcut.catalogue.shared.option.travelDown") else source
                else -> source
            }
            else -> source
        }
        "concat.split-screen" -> when (param.key) {
            "tiles" -> when (value) {
                0.0 -> if (pkg.kind == "effect" && source == "Two Across") this.text("bkcut.catalogue.splitScreen.param.tiles.v0") else source
                1.0 -> if (pkg.kind == "effect" && source == "Two Down") this.text("bkcut.catalogue.splitScreen.param.tiles.v1") else source
                2.0 -> if (pkg.kind == "effect" && source == "Three Across") this.text("bkcut.catalogue.splitScreen.param.tiles.v2") else source
                3.0 -> if (pkg.kind == "effect" && source == "Three Down") this.text("bkcut.catalogue.splitScreen.param.tiles.v3") else source
                4.0 -> if (pkg.kind == "effect" && source == "Four") this.text("bkcut.catalogue.splitScreen.param.tiles.v4") else source
                5.0 -> if (pkg.kind == "effect" && source == "Nine") this.text("bkcut.catalogue.splitScreen.param.tiles.v5") else source
                else -> source
            }
            else -> source
        }
        "concat.zoom-transition" -> when (param.key) {
            "direction" -> when (value) {
                0.0 -> if (pkg.kind == "transition" && source == "In") this.text("bkcut.catalogue.zoomTransition.param.direction.v0") else source
                1.0 -> if (pkg.kind == "transition" && source == "Out") this.text("bkcut.catalogue.zoomTransition.param.direction.v1") else source
                else -> source
            }
            else -> source
        }
        else -> source
    }
}

/** Original terms keep working alongside the displayed language. */
fun MobileLocale.catalogueMatches(pkg: PackageInfo, query: String): Boolean {
    val term = query.trim()
    if (term.isEmpty()) return true
    return listOf(
        pkg.name, pkg.category, pkg.description,
        catalogueName(pkg), catalogueCategory(pkg).text, catalogueDescription(pkg),
    ).any { it.contains(term, ignoreCase = true) }
}
