package main

// Public trackers added to every torrent (the same idea as the phone app's peer mode): magnet
// links often name only one or two, and asking more finds peers sooner.
func publicTrackers() []string {
	return []string{
		"udp://tracker.opentrackr.org:1337/announce",
		"udp://open.demonii.com:1337/announce",
		"udp://open.stealth.si:80/announce",
		"udp://tracker.torrent.eu.org:451/announce",
		"udp://exodus.desync.com:6969/announce",
		"udp://explodie.org:6969/announce",
		"udp://tracker.dler.org:6969/announce",
		"udp://opentracker.io:6969/announce",
	}
}
