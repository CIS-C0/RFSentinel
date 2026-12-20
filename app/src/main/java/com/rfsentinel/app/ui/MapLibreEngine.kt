package com.rfsentinel.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import com.rfsentinel.app.util.Permissions
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.OnCameraTrackingChangedListener
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LayoutPropertyValue
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PaintPropertyValue
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.PropertyValue
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

/** [MapEngine] on MapLibre with OpenFreeMap's vector maps (free, no account, no key). */
internal class MapLibreEngine(private val context: Context) : MapEngine {

    companion object {
        /** OpenFreeMap: OpenStreetMap vector tiles, free, no account, no key, no cookies. */
        /**
         * OpenFreeMap's style once map tiles are allowed ([com.rfsentinel.app.util.Online]); a plain background until
         * then, so nothing is fetched and RF Sentinel's own layers still draw on it.
         */
        fun style(dark: Boolean): Style.Builder =
            if (com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.MAP)) Style.Builder().fromUri(if (dark) DARK_STYLE else LIGHT_STYLE)
            else Style.Builder().fromJson("""{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"${if (dark) "#2B3142" else "#E8E6E1"}"}}]}""")

        const val LIGHT_STYLE = "https://tiles.openfreemap.org/styles/liberty"
        /** A navy night map (like Waze's), lifted further in [nightTweaks]: OpenFreeMap's "dark" is near black. */
        const val DARK_STYLE = "https://tiles.openfreemap.org/styles/fiord"

        /**
         * The day map in Mapbox Standard's brighter colours: cool grey ground instead of beige, sky-blue water, vivid
         * greens, yellow / orange highways, white streets. Same layers, only their colours.
         */
        fun dayTweaks(style: Style) {
            fun fill(id: String, color: String, opacity: Float? = null) = style.getLayer(id)?.setProperties(
                *listOfNotNull(PropertyFactory.fillColor(color), opacity?.let { PropertyFactory.fillOpacity(it) }).toTypedArray())
            style.getLayer("background")?.setProperties(PropertyFactory.backgroundColor("#EEF0F3"))
            fill("landuse_residential", "#E6E8EC", 0.6f)
            fill("water", "#62C6F2")
            listOf("waterway_tunnel", "waterway_river", "waterway_other").forEach { style.getLayer(it)?.setProperties(PropertyFactory.lineColor("#62C6F2")) }
            fill("park", "#9CDB7E", 0.8f)
            style.getLayer("park_outline")?.setProperties(PropertyFactory.lineColor("#8CCF6E"))
            fill("landcover_grass", "#A8E08C", 0.7f)
            fill("landcover_wood", "#7FCB6A", 0.7f)
            // Buildings warm beige, apart from the grey ground (as on Mapbox).
            fill("building", "#F3EEE6")
            style.getLayer("building-3d")?.setProperties(PropertyFactory.fillExtrusionColor("#F8F3EC"), PropertyFactory.fillExtrusionOpacity(0.9f))
            // Roads: tunnel_, road_ and bridge_ layers share their suffixes.
            val roads = mapOf(
                "motorway" to "#FFC14D", "motorway_link" to "#FFC14D", "motorway_casing" to "#E89A3C", "motorway_link_casing" to "#E89A3C",
                "trunk_primary" to "#FFE58A", "secondary_tertiary" to "#FFE58A", "link" to "#FFE58A",
                "trunk_primary_casing" to "#E0B860", "secondary_tertiary_casing" to "#E0B860", "link_casing" to "#E0B860",
                "minor" to "#FFFFFF", "street" to "#FFFFFF", "service_track" to "#FFFFFF",
                "minor_casing" to "#D2D6DC", "street_casing" to "#D2D6DC", "service_track_casing" to "#D2D6DC")
            for ((suffix, color) in roads) for (prefix in listOf("tunnel_", "road_", "bridge_"))
                style.getLayer(prefix + suffix)?.setProperties(PropertyFactory.lineColor(color))
        }

        const val CREDIT = "© OpenFreeMap © OpenMapTiles © OpenStreetMap contributors"
        private const val BUILDINGS = "rf-buildings-3d"
        /** A clear picture, for the puck layers that must show nothing. */
        private const val BLANK = "rf-puck-blank"
        private const val GRASS = "rf-night-grass"
        /** Style properties whose value is a plain array, not an expression. */
        private val ARRAY_PROPERTIES = setOf("text-font", "text-offset", "icon-offset", "line-dasharray", "text-variable-anchor", "text-translate", "icon-translate", "circle-translate", "fill-translate", "line-translate")

        /** MapLibre's one-time set-up, with the renderer [MapSafety] allows: Vulkan where the phone has it, else OpenGL. */
        internal fun start(context: Context) {
            MapLibre.getInstance(context.applicationContext, null, WellKnownTileServer.MapLibre, MapSafety.renderer(context))
            runCatching { org.maplibre.android.offline.OfflineManager.getInstance(context.applicationContext).setMaximumAmbientCacheSize(MapEngine.TILE_CACHE_BYTES, null) }
        }

        /** A style JSON value as MapLibre wants it: expressions, float numbers, typed arrays. */
        internal fun value(name: String, v: Any?): Any? = when {
            v is JSONArray && name in ARRAY_PROPERTIES ->
                if (v.length() > 0 && v.get(0) is String) Array(v.length()) { v.getString(it) }
                else Array(v.length()) { v.getDouble(it).toFloat() }
            v is JSONArray -> Expression.Converter.convert(v.toString())
            v is Number -> v.toFloat()
            else -> v
        }
    }

    override val provider = MapEngine.Provider.OPENFREEMAP
    override val credit = CREDIT
    override val labelFont = listOf("Noto Sans Regular")

    init { start(context) }

    override val view = MapView(context, MapLibreMapOptions.createFromAttributes(context))
    private var map: MapLibreMap? = null

    override var onCameraMove: (() -> Unit)? = null
    override var onIdle: (() -> Unit)? = null
    override var onClick: ((Float, Float) -> Unit)? = null
    override var onLongClick: ((Double, Double) -> Unit)? = null
    override var onUserGesture: (() -> Unit)? = null
    override var onFollowDismissed: (() -> Unit)? = null
    override var onFailed: (() -> Unit)? = null

    override fun onCreate(state: Bundle?) = view.onCreate(state)
    override fun onStart() = view.onStart()
    override fun onResume() = view.onResume()
    override fun onPause() = view.onPause()
    override fun onStop() = view.onStop()
    override fun onLowMemory() = view.onLowMemory()
    override fun onSaveInstanceState(out: Bundle) = view.onSaveInstanceState(out)
    override fun onDestroy() { map = null; view.onDestroy() }

    override fun whenReady(ready: () -> Unit) {
        view.getMapAsync { m ->
            map = m
            m.uiSettings.isCompassEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isAttributionEnabled = false // the credit line on the map instead
            m.uiSettings.isTiltGesturesEnabled = true
            m.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) onUserGesture?.invoke()
            }
            m.addOnCameraMoveListener { onCameraMove?.invoke() }
            m.addOnCameraIdleListener { onIdle?.invoke() }
            m.addOnMapClickListener { at ->
                val p = m.projection.toScreenLocation(at)
                onClick?.invoke(p.x, p.y)
                false
            }
            m.addOnMapLongClickListener { at ->
                onLongClick?.invoke(at.latitude, at.longitude)
                onLongClick != null
            }
            ready()
        }
    }

    // ---- style ----

    override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) {
        val m = map ?: return
        val online = com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.MAP)
        m.setStyle(style(dark)) { style ->
            if (online) runCatching { if (dark) nightTweaks(style) else dayTweaks(style) }
            addMarkerImage(style)
            loaded(true)
        }
    }

    /**
     * The night map, made easier to read at a glance: residential areas drawn near-white in
     * OpenFreeMap's navy style go navy, roads lighter than the ground (as in Waze at night), and
     * 3D buildings, which the style hasn't got.
     */
    private fun nightTweaks(style: Style) {
        // Ground a little lighter, water deeper, and nature green (the style has no green at all).
        style.getLayer("background")?.setProperties(PropertyFactory.backgroundColor("#4D5977"))
        style.getLayer("water")?.setProperties(PropertyFactory.fillColor("#2C3B60"))
        style.getLayer("landuse_residential")?.setProperties(PropertyFactory.fillColor("#58647F"), PropertyFactory.fillOpacity(0.45f))
        style.getLayer("park")?.setProperties(PropertyFactory.fillColor("#3E6E52"), PropertyFactory.fillOpacity(0.7f))
        style.getLayer("park_outline")?.setProperties(PropertyFactory.lineColor("#4F8463"))
        style.getLayer("landcover_wood")?.setProperties(PropertyFactory.fillColor("#3A6650"),
            PropertyFactory.fillOpacity(Expression.interpolate(Expression.linear(), Expression.zoom(),
                Expression.stop(8, 0.4f), Expression.stop(12, 0.7f))))
        style.getLayer("building")?.setProperties(PropertyFactory.fillColor("#5F6B8A"), PropertyFactory.fillOpacity(0.6f))
        addPlaceLabels(style)
        if (style.getLayer("night-oneway") == null) NightLabels.layers.forEach { runCatching { addLayerTo(style, JSONObject(it)) } }
        // Labels: the style's grey-blue text with faint halos disappears on the ground; near-white on a dark outline instead.
        for (layer in style.layers) {
            if (layer !is SymbolLayer || layer.id.startsWith("rf-") || layer.id.startsWith("night-shield")) continue
            val road = layer.id.contains("highway") || layer.id.contains("water") || layer.id.contains("path")
            layer.setProperties(
                PropertyFactory.textColor(if (road) "#D3DCEC" else "#EEF3FA"),
                PropertyFactory.textHaloColor("#1C2436"),
                PropertyFactory.textHaloWidth(1.6f),
                PropertyFactory.textHaloBlur(0.3f),
                PropertyFactory.textOpacity(1f))
        }
        if (style.getLayer(GRASS) == null) {
            // Grass, meadows and farmland, which the night style doesn't draw: a fainter green, under the woods.
            val grass = FillLayer(GRASS, "openmaptiles").withSourceLayer("landcover").withProperties(
                PropertyFactory.fillColor("#41694F"), PropertyFactory.fillOpacity(0.45f)
            ).withFilter(Expression.Converter.convert("""["match", ["get", "class"], ["grass", "farmland"], true, false]"""))
            if (style.getLayer("landcover_wood") != null) style.addLayerBelow(grass, "landcover_wood") else style.addLayerAbove(grass, "water")
        }
        style.getLayer("highway_minor")?.setProperties(PropertyFactory.lineColor("#6A7899"))
        style.getLayer("highway_major_inner")?.setProperties(PropertyFactory.lineColor("#8190B3"))
        style.getLayer("highway_major_subtle")?.setProperties(PropertyFactory.lineColor("#8190B3"))
        style.getLayer("highway_motorway_inner")?.setProperties(PropertyFactory.lineColor("#9AA8CB"))
        style.getLayer("highway_motorway_subtle")?.setProperties(PropertyFactory.lineColor("#9AA8CB"))
        if (style.getLayer(BUILDINGS) == null) {
            val buildings = FillExtrusionLayer(BUILDINGS, "openmaptiles").withSourceLayer("building").withProperties(
                PropertyFactory.fillExtrusionColor("#36425F"),
                PropertyFactory.fillExtrusionHeight(Expression.get("render_height")),
                PropertyFactory.fillExtrusionBase(Expression.get("render_min_height")),
                PropertyFactory.fillExtrusionOpacity(0.8f)
            ).apply { minZoom = 14f }
            val firstLabel = style.layers.firstOrNull { it is SymbolLayer }?.id
            if (firstLabel != null) style.addLayerBelow(buildings, firstLabel) else style.addLayer(buildings)
        }
    }

    /**
     * Shops, businesses, landmarks and transit stops, which the night style doesn't draw at all (the
     * light map does): the same layers, icons and zoom levels as the light map, from the same tiles.
     */
    private fun addPlaceLabels(style: Style) {
        if (style.getLayer("night-poi-r1") != null) return
        fun ex(json: String) = Expression.Converter.convert(json)
        val name = ex("""["coalesce", ["get", "name_en"], ["get", "name"]]""")
        val icon = ex("""["match", ["get", "subclass"], ["florist", "furniture"], ["get", "subclass"], ["get", "class"]]""")
        fun poi(id: String, minZoom: Float, filter: String) = SymbolLayer(id, "openmaptiles").withSourceLayer("poi").withFilter(ex(filter))
            .withProperties(PropertyFactory.iconImage(icon), PropertyFactory.textField(name),
                PropertyFactory.textFont(arrayOf("Noto Sans Italic")), PropertyFactory.textSize(12f),
                PropertyFactory.textAnchor("top"), PropertyFactory.textOffset(arrayOf(0f, 0.6f)), PropertyFactory.textMaxWidth(9f))
            .also { it.minZoom = minZoom }
        val point = """["match", ["geometry-type"], ["MultiPoint", "Point"], true, false]"""
        val layers = listOf(
            poi("night-poi-r20", 17f, """["all", $point, [">=", ["get", "rank"], 20]]"""),
            poi("night-poi-r7", 16f, """["all", $point, [">=", ["get", "rank"], 7], ["<", ["get", "rank"], 20]]"""),
            poi("night-poi-r1", 15f, """["all", $point, [">=", ["get", "rank"], 1], ["<", ["get", "rank"], 7]]"""),
            SymbolLayer("night-poi-transit", "openmaptiles").withSourceLayer("poi")
                .withFilter(ex("""["match", ["get", "class"], ["airport", "bus", "rail"], true, false]"""))
                .withProperties(PropertyFactory.iconImage(ex("""["to-string", ["get", "class"]]""")), PropertyFactory.iconSize(0.7f),
                    PropertyFactory.textField(name), PropertyFactory.textFont(arrayOf("Noto Sans Italic")), PropertyFactory.textSize(12f),
                    PropertyFactory.textAnchor("left"), PropertyFactory.textOffset(arrayOf(0.9f, 0f)), PropertyFactory.textMaxWidth(9f))
        )
        layers.forEach { style.addLayer(it) }
    }

    private fun style(): Style? = map?.style?.takeIf { it.isFullyLoaded }
    override val styleLoaded get() = style() != null
    override fun hasSource(id: String) = style()?.getSource(id) != null
    override fun addImage(id: String, bitmap: Bitmap) { style()?.addImage(id, bitmap) }
    override fun addSource(id: String) { style()?.addSource(GeoJsonSource(id)) }
    override fun setData(source: String, geoJson: String) { style()?.getSourceAs<GeoJsonSource>(source)?.setGeoJson(geoJson) }

    override fun addLayer(json: JSONObject) { style()?.let { addLayerTo(it, json) } }

    private fun addLayerTo(style: Style, json: JSONObject) {
        val id = json.getString("id"); val src = json.getString("source")
        val layer: Layer = when (val type = json.getString("type")) {
            "circle" -> CircleLayer(id, src)
            "fill" -> FillLayer(id, src)
            "line" -> LineLayer(id, src)
            "symbol" -> SymbolLayer(id, src)
            "heatmap" -> HeatmapLayer(id, src)
            "fill-extrusion" -> FillExtrusionLayer(id, src)
            else -> throw IllegalArgumentException("layer type $type")
        }
        if (json.has("source-layer")) when (layer) {
            is CircleLayer -> layer.sourceLayer = json.getString("source-layer")
            is FillLayer -> layer.sourceLayer = json.getString("source-layer")
            is LineLayer -> layer.sourceLayer = json.getString("source-layer")
            is SymbolLayer -> layer.sourceLayer = json.getString("source-layer")
            else -> {}
        }
        val props = ArrayList<PropertyValue<*>>()
        json.optJSONObject("layout")?.let { o -> o.keys().forEach { k -> props += LayoutPropertyValue(k, value(k, o.get(k))) } }
        json.optJSONObject("paint")?.let { o -> o.keys().forEach { k -> props += PaintPropertyValue(k, value(k, o.get(k))) } }
        layer.setProperties(*props.toTypedArray())
        json.optJSONArray("filter")?.let { f ->
            val e = Expression.Converter.convert(f.toString())
            when (layer) {
                is CircleLayer -> layer.setFilter(e); is FillLayer -> layer.setFilter(e); is LineLayer -> layer.setFilter(e)
                is SymbolLayer -> layer.setFilter(e); is HeatmapLayer -> layer.setFilter(e); is FillExtrusionLayer -> layer.setFilter(e)
            }
        }
        if (json.has("minzoom")) layer.minZoom = json.getDouble("minzoom").toFloat()
        style.addLayer(layer)
    }

    override fun setPaint(layer: String, name: String, value: String) {
        style()?.getLayer(layer)?.setProperties(PaintPropertyValue(name, value))
    }

    // ---- camera ----

    override val camera: MapEngine.Camera get() {
        val c = map?.cameraPosition ?: return MapEngine.Camera(0.0, 0.0, 0.0, 0.0, 0.0)
        return MapEngine.Camera(c.target?.latitude ?: 0.0, c.target?.longitude ?: 0.0, c.zoom, c.bearing, c.tilt)
    }

    override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {
        val m = map ?: return
        m.cameraPosition = CameraPosition.Builder(m.cameraPosition).target(LatLng(lat, lon)).apply { zoom?.let { zoom(it) } }.build()
    }

    override fun zoomTo(zoom: Double) { map?.moveCamera(CameraUpdateFactory.zoomTo(zoom)) }

    override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {
        val m = map ?: return
        val b = CameraPosition.Builder(m.cameraPosition)
        if (lat != null && lon != null) b.target(LatLng(lat, lon))
        zoom?.let { b.zoom(it) }; bearing?.let { b.bearing(it) }; tilt?.let { b.tilt(it) }
        if (flat) b.padding(0.0, 0.0, 0.0, 0.0)
        m.animateCamera(CameraUpdateFactory.newCameraPosition(b.build()), ms.toInt().coerceAtLeast(1))
    }

    override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {
        val m = map ?: return
        if (points.isEmpty()) return
        if (points.size == 1) { jumpTo(points[0].first, points[0].second); return }
        val b = LatLngBounds.Builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build()
        m.moveCamera(CameraUpdateFactory.newLatLngBounds(b, paddingPx, paddingPx, paddingPx, bottomPx))
    }

    override fun visibleBox(): MapEngine.Box? {
        val v = runCatching { map?.projection?.visibleRegion?.latLngBounds }.getOrNull() ?: return null
        return MapEngine.Box(v.latitudeNorth, v.longitudeEast, v.latitudeSouth, v.longitudeWest)
    }

    override fun toLatLon(x: Float, y: Float): Pair<Double, Double>? =
        map?.projection?.fromScreenLocation(PointF(x, y))?.let { it.latitude to it.longitude }

    override fun setMinZoom(zoom: Double) { map?.setMinZoomPreference(zoom) }

    override fun query(box: RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
        val m = map ?: return result(layers.map { emptyList() })
        result(layers.map { (layer, key) ->
            runCatching { m.queryRenderedFeatures(box, layer).mapNotNull { f -> if (f.hasProperty(key)) f.getStringProperty(key) else null } }
                .getOrDefault(emptyList())
        })
    }

    // ---- your position ----

    private fun component(): LocationComponent? =
        map?.let { runCatching { it.locationComponent }.getOrNull() }?.takeIf { it.isLocationComponentActivated }

    override val puckOn get() = component() != null

    private var marker: Bitmap? = null
    private var markerName: String? = null
    private var markerVersion = 0

    private fun puckOptions(name: String?) = LocationComponentOptions.builder(context)
        .pulseEnabled(false)
        .accuracyAnimationEnabled(false)
        .trackingGesturesManagement(true) // a one-finger pan stops following; a pinch keeps it
        .apply {
            if (name != null) {
                // The marker keeps its size at every zoom (it is drawn at the size chosen in Settings).
                gpsName(name).foregroundName(name).foregroundStaleName(name).bearingName(name)
                    // The engine's own arrow, ring and shadow behind it are replaced by nothing.
                    .backgroundName(BLANK).backgroundStaleName(BLANK).elevation(0f)
                    .minZoomIconScale(1f).maxZoomIconScale(1f)
            }
        }.build()

    /** The marker's picture in the current style (a style that loads later needs it again). */
    private fun addMarkerImage(style: Style) {
        marker?.let { b -> markerName?.let { style.addImage(it, b); style.addImage(BLANK, Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)) } }
    }

    // No 3D models on MapLibre: the flat picture.
    override val draws3dMarker = false
    override fun setMarker3d(model: java.io.File?, size: Float) {}

    override fun setMarker(bitmap: Bitmap?) {
        marker = bitmap
        markerName = bitmap?.let { "rf-puck-${++markerVersion}" }
        val style = style()
        if (style != null) addMarkerImage(style)
        // A running puck changes picture at once (the name is new, so the old one is not reused).
        component()?.applyStyle(puckOptions(markerName))
    }

    @SuppressLint("MissingPermission") // checked first
    override fun startPuck(): Boolean {
        val m = map ?: return false
        val style = style() ?: return false
        if (!Permissions.granted(context, android.Manifest.permission.ACCESS_FINE_LOCATION)) return false
        val lc = m.locationComponent
        // Light / dark switch: the component moves to the new style by itself.
        if (!lc.isLocationComponentActivated) {
            addMarkerImage(style)
            val options = puckOptions(markerName)
            // Fixes come from the screen, so slow ones can keep the last real heading before the map sees them.
            lc.activateLocationComponent(LocationComponentActivationOptions.builder(context, style)
                .useDefaultLocationEngine(false)
                .locationComponentOptions(options)
                .build())
            lc.isLocationComponentEnabled = true
            lc.renderMode = RenderMode.GPS
            lc.addOnCameraTrackingChangedListener(object : OnCameraTrackingChangedListener {
                override fun onCameraTrackingDismissed() { onFollowDismissed?.invoke() }
                override fun onCameraTrackingChanged(mode: Int) {}
            })
        }
        return true
    }

    override fun pushFix(fix: Location) { component()?.forceLocationUpdate(fix) }

    private var reapply: Runnable? = null

    override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {
        val lc = component() ?: return
        reapply?.let { view.removeCallbacks(it) }; reapply = null
        if (mode == MapEngine.Follow.NONE) { lc.cameraMode = CameraMode.NONE; return }
        // The component ignores padding / tilt / zoom while its camera mode is changing, so they go first,
        // and once more when the change is over (a mode switch no longer leaves the old angle or zoom).
        fun look(duration: Long) {
            topPaddingPx?.let { lc.paddingWhileTracking(doubleArrayOf(0.0, it, 0.0, 0.0), duration) }
            lc.tiltWhileTracking(tilt, duration)
            zoom?.let { lc.zoomWhileTracking(it, duration) }
        }
        look(ms)
        // Never 0 ms: the component only stops "transitioning" when an animated move ends, and a 0 ms move
        // is not one, so it would never follow again (not even after the follow button: same mode, ignored).
        lc.setCameraMode(if (mode == MapEngine.Follow.HEADING) CameraMode.TRACKING_GPS else CameraMode.TRACKING, ms.coerceAtLeast(1), null, null, null, null)
        // Also after an instant switch (the map opening already in 3D): the angle set above was dropped.
        Runnable { if (component() != null) look(if (ms > 0) 400 else 0) }.also { reapply = it; view.postDelayed(it, ms + 250) }
        val m = map
        if (mode == MapEngine.Follow.NORTH && m != null && m.cameraPosition.bearing != 0.0) m.animateCamera(CameraUpdateFactory.bearingTo(0.0), 600)
    }

    override fun placeBranding(topPx: Int, atEnd: Boolean) {}
}
