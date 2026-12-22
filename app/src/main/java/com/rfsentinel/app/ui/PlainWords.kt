package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Tier

/**
 * The top of a device's page in plain words: what it is, whether to believe it, what you can do. The evidence, numbers and
 * addresses stay below for whoever wants them. Says what a match can't tell, and gives no legal advice.
 */
object PlainWords {
    /** The three lines; [sure] and [next] are empty for a device that isn't flagged and needs nothing. */
    data class Words(val what: String, val sure: String = "", val next: String = "")

    fun match(category: Category, tier: Tier, following: Boolean, inRange: Boolean): Words = Words(
        what(category),
        (if (following) "It has been moving with you. That can also be someone travelling the same way. " else "") + when (tier) {
            Tier.STRONG -> "Strong match: few other things send this signal."
            Tier.MEDIUM -> "Probable match: usually right, but other products can look the same."
            Tier.WEAK -> "Weak match: often something else. Don't rely on it alone."
        },
        if (!inRange) "It's out of range now. Its last signal and the reasons are below."
        else next(category, following)
    )

    private fun what(c: Category): String = when (c) {
        Category.BODY_CAM -> "Equipment of a body camera maker. Police wear these; so do some security guards and transit staff."
        Category.ALPR -> "A camera that reads licence plates or enforces traffic rules. Usually fixed to a pole or a trailer."
        Category.AUDIO_SENSOR -> "A sensor that listens for loud sounds such as gunshots. Usually fixed high on a pole."
        Category.PUBLIC_SAFETY -> "Gear from a maker that sells mostly to police, fire and ambulance. Shops and warehouses use some of it too."
        Category.MOBILE_PRINTER -> "A portable printer. Some police cars print tickets with one; couriers and technicians use the same models."
        Category.DRONE -> "A drone or its remote control. Most belong to hobbyists and photographers."
        Category.TRACKER -> "A small tag that finds lost things, like keys or a bag. It seems to be away from its owner."
        Category.GLASSES -> "Glasses that can take photos or video. Whether they're recording can't be heard."
        Category.NETWORK_CAMERA -> "A home or shop camera on someone's WiFi. Where it points can't be heard."
        Category.OTHER_CAMERA -> "A small camera that connects by itself: an action camera, or one that can be hidden."
        Category.CELL_ANOMALY -> "The phone network behaved in a way a fake cell tower can cause. Works on the network cause it too."
        Category.GNSS -> "Satellite positions look disturbed. Tunnels, tall buildings and jammers all do this."
        Category.RADIO -> "A two-way radio transmitting near you. Who holds it can't be told from the signal alone."
        Category.AIRCRAFT -> "An aircraft listed as police or government."
        Category.POLICE_REPORT -> "A report from another driver. Whoever it was about may have left."
        Category.SKIMMER -> "A Bluetooth part that has been found in card skimmers. Many harmless gadgets use the same part."
        Category.HACKER -> "A tool for testing wireless security, or signs of one in use. Hobbyists carry them too."
        Category.V2X -> "A vehicle or traffic light talking over car radio."
        Category.CUSTOM -> "It matches a rule on your watchlist."
    }

    private fun next(c: Category, following: Boolean): String = when {
        following -> "Do you know whose it is? If not, Locate gets you to it: check bags, coat pockets and the car. If you feel unsafe, go where there are people."
        c == Category.TRACKER -> "Someone else's tag passing by is normal. You're warned if it keeps moving with you."
        c == Category.SKIMMER -> "At a pump or cash machine, pay another way or use another one. Locate shows if the signal comes from it."
        c == Category.CELL_ANOMALY || c == Category.GNSS || c == Category.AIRCRAFT || c == Category.POLICE_REPORT -> "The details are below."
        c == Category.CUSTOM -> "Locate helps you find it. Edit the rule with Watchlist."
        else -> "Locate helps you find it: walk, and follow the rising signal. If it's harmless, tap Whitelist or False alert and it stops alerting."
    }

    /** A device nothing matched. [camera]: its type says it's a camera, the one that worries people without being flagged. */
    fun ordinary(camera: Boolean): Words = if (camera)
        Words("A home or shop camera, heard through its WiFi or Bluetooth. Very common, and not flagged. Where it points can't be heard.")
    else Words("An everyday device: nothing it sends matches what you're looking for.")

    /** The page of something saved with no match and not heard now. */
    val GONE = Words("Not flagged when it was last heard.")
}
