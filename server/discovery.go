package main

import (
	"encoding/json"
	"log"
	"net"
	"strings"
)

const discoveryQuestion = "SEEDSTREAM_DISCOVER_1"

// answerDiscovery lets the phone app find this PC on the home Wi-Fi: it broadcasts a question on
// this UDP port and every Seed Stream Server answers with its name and port.
func answerDiscovery(port int, settings *Settings) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{Port: port})
	if err != nil {
		log.Printf("phones can't find this PC by themselves (UDP %d: %v); typing its address still works", port, err)
		return
	}
	defer conn.Close()
	buffer := make([]byte, 512)
	for {
		n, from, err := conn.ReadFromUDP(buffer)
		if err != nil {
			log.Printf("discovery stopped: %v", err)
			return
		}
		if strings.TrimSpace(string(buffer[:n])) != discoveryQuestion {
			continue
		}
		c := settings.Get()
		answer, _ := json.Marshal(map[string]any{"app": appID, "id": c.ID, "name": c.Name, "port": c.Port, "version": version})
		_, _ = conn.WriteToUDP(answer, from)
	}
}
