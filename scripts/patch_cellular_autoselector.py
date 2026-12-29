import json
import shutil
import stat
import subprocess
import sys
from pathlib import Path


MODULE = "github.com/sagernet/sing-box"


def replace_once(path: Path, before: str, after: str):
    content = path.read_text()
    count = content.count(before)
    if count != 1:
        raise ValueError(f"Unexpected upstream source in {path.name}: expected one patch point, found {count}")
    path.write_text(content.replace(before, after), newline="\n")


def patch(core: Path):
    info = json.loads(subprocess.check_output(["go", "mod", "download", "-json", MODULE], cwd=core))
    version = info.get("Version", "")
    if not version.startswith("v1.11.16-0.20261003011458-"):
        raise ValueError(f"Unexpected sing-box version {version!r}; review the cellular failover patch")
    if info.get("Error") or not info.get("Dir"):
        raise ValueError(f"Could not resolve sing-box source: {info.get('Error', 'missing source directory')}")

    target = core / ".qthrone" / "sing-box-cellular"
    if target.exists():
        target.chmod(target.stat().st_mode | stat.S_IWRITE | stat.S_IREAD)
        for old_file in target.rglob("*"):
            old_file.chmod(old_file.stat().st_mode | stat.S_IWRITE | stat.S_IREAD)
        shutil.rmtree(target)
    shutil.copytree(info["Dir"], target, ignore=shutil.ignore_patterns(".git", "vendor"))
    # Go's module cache marks source files read-only. copytree preserves those
    # modes, but the patch below must edit the copied sources.
    for copied_path in target.rglob("*"):
        copied_path.chmod(copied_path.stat().st_mode | stat.S_IWUSR)

    options = target / "option" / "group.go"
    replace_once(options,
        '\tPinned string `json:"pinned,omitempty"`',
        '\tPinned string `json:"pinned,omitempty"`\n\t// PinnedFailoverFailures delays cellular reserve traffic until repeated real probe failures.\n\tPinnedFailoverFailures int `json:"pinned_failover_failures,omitempty"`')

    health = target / "protocol" / "group" / "autoselector_health.go"
    replace_once(health,
        '\tprobes    int\n',
        '\tprobes    int\n\tconsecutiveProbeFailures int\n')
    replace_once(health,
        '\th.probes++\n\th.lastProbe = at\n\tif value != rttFailed && value != rttUntested {\n\t\th.lastOK = at\n\t}\n',
        '\th.probes++\n\th.lastProbe = at\n\tif value == rttFailed {\n\t\th.consecutiveProbeFailures++\n\t} else if value != rttUntested {\n\t\th.consecutiveProbeFailures = 0\n\t\th.lastOK = at\n\t}\n')

    selector = target / "protocol" / "group" / "autoselector.go"
    dial_result = 'func (s *AutoSelector) noteDialResult(detour adapter.Outbound, network string, err error) {\n'
    replace_once(selector, dial_result, dial_result +
        '\tif err != nil && canceledLocalDial(err) { return }\n')
    replace_once(selector,
        '\ts.restoreWarm(options.Warm, time.Now())\n',
        '\ts.restoreWarm(options.Warm, time.Now())\n\t// Restored health informs ranking, but warm samples are not consecutive live probe failures.\n\tfor _, health := range s.members {\n\t\thealth.consecutiveProbeFailures = 0\n\t}\n')
    replace_once(selector,
        '\tfor _, health := range s.members {\n\t\trolledSamples += health.rollbackFailuresSince(since)\n',
        '\tfor _, health := range s.members {\n\t\t// Do not carry a failover streak through a confirmed local network outage.\n\t\thealth.consecutiveProbeFailures = 0\n\t\trolledSamples += health.rollbackFailuresSince(since)\n')
    replace_once(selector,
        '\twasSuspended := s.suspended\n\ts.suspended = false\n\ts.suspendedSince = time.Time{}\n',
        '\twasSuspended := s.suspended\n\tif wasSuspended {\n\t\t// Start a fresh streak after the local network has recovered.\n\t\tfor _, health := range s.members {\n\t\t\thealth.consecutiveProbeFailures = 0\n\t\t}\n\t}\n\ts.suspended = false\n\ts.suspendedSince = time.Time{}\n')
    replace_once(selector,
        '\t\tif isLocalNetworkError(err) {\n\t\t\tgo s.assessOutage()\n\t\t\tcontinue\n\t\t}\n\t\t// One failed probe is a signal, not a verdict',
        '\t\tif isLocalNetworkError(err) || s.networkInterfaceDown() {\n\t\t\t// The default route is gone; suspend before this probe can count toward failover.\n\t\t\tgo s.assessOutage()\n\t\t\tcontinue\n\t\t}\n\t\t// One failed probe is a signal, not a verdict')
    replace_once(selector,
        '\tpinnedTag        string\n',
        '\tpinnedTag        string\n\tpinnedFailoverFailures int\n')
    replace_once(selector,
        '\tif common.Contains(s.tags, options.Pinned) {\n\t\ts.pinnedTag = options.Pinned\n\t}',
        '\ts.pinnedFailoverFailures = options.PinnedFailoverFailures\n\tif common.Contains(s.tags, options.Pinned) {\n\t\ts.pinnedTag = options.Pinned\n\t}')
    replace_once(selector,
        '\tif !loaded || node.tier != tierHealthy {\n\t\treturn nil\n\t}\n\tdetour, loaded := s.outbounds[s.pinnedTag]',
        '\tif !loaded {\n\t\treturn nil\n\t}\n\tif node.tier != tierHealthy {\n\t\thealth := s.members[s.pinnedTag]\n\t\tif s.pinnedFailoverFailures <= 0 || health == nil || health.consecutiveProbeFailures >= s.pinnedFailoverFailures {\n\t\t\treturn nil\n\t\t}\n\t}\n\tdetour, loaded := s.outbounds[s.pinnedTag]')
    replace_once(selector,
        '\tif len(candidates) == 0 {\n\t\t// Nothing qualified for this network.',
        '\tif len(candidates) == 0 {\n\t\t// After the configured failures, wait for an actually qualified reserve.\n\t\tif s.pinnedFailoverFailures > 0 && s.pinnedTag != "" {\n\t\t\tif health := s.members[s.pinnedTag]; health != nil && health.consecutiveProbeFailures >= s.pinnedFailoverFailures {\n\t\t\t\treturn\n\t\t\t}\n\t\t}\n\t\t// Nothing qualified for this network.')
    replace_once(selector,
        '\t// Balancing and a pinned member are contradictory instructions; the explicit\n\t// one wins. Spreading traffic resumes by itself once the pin is released or\n\t// the member stops being healthy.\n\tbalancing := s.balance && s.pinnedTag == ""',
        '\t// Before the configured consecutive-probe threshold, keep traffic on the\n\t// cellular pin even when it is temporarily unhealthy. Never leak traffic to\n\t// a reserve during a short WDTT interruption.\n\tif s.pinnedFailoverFailures > 0 && s.pinnedTag != "" {\n\t\tif health := s.members[s.pinnedTag]; health != nil && health.consecutiveProbeFailures < s.pinnedFailoverFailures {\n\t\t\tif pinned := s.outbounds[s.pinnedTag]; pinned != nil && common.Contains(pinned.Network(), network) && !tried[pinned.Tag()] {\n\t\t\t\treturn pinned\n\t\t\t}\n\t\t}\n\t}\n\t// Balancing and a pinned member are contradictory instructions; the explicit\n\t// one wins. Spreading traffic resumes by itself once the pin is released or\n\t// the member stops being healthy.\n\tbalancing := s.balance && s.pinnedTag == ""')
    replace_once(selector,
        '\t// Balancing and a pinned member are contradictory instructions; the explicit\n\t// one wins. Spreading traffic resumes by itself once the pin is released or\n\t// the member stops being healthy.\n\tbalancing := s.balance && s.pinnedTag == ""',
        '\t// Until five (or the configured number of) consecutive real probe failures,\n\t// keep traffic on the pin. Once the threshold is met, use only a qualified reserve.\n\tif s.pinnedFailoverFailures > 0 && s.pinnedTag != "" {\n\t\thealth := s.members[s.pinnedTag]\n\t\tif health != nil && health.consecutiveProbeFailures < s.pinnedFailoverFailures {\n\t\t\tif pinned := s.outbounds[s.pinnedTag]; pinned != nil && common.Contains(pinned.Network(), network) && !tried[pinned.Tag()] {\n\t\t\t\treturn pinned\n\t\t\t}\n\t\t\treturn nil\n\t\t}\n\t\tfor _, tag := range s.qualified {\n\t\t\tif tag == s.pinnedTag {\n\t\t\t\tcontinue\n\t\t\t}\n\t\t\tif detour := s.usableLocked(tag, network, tried, now, false); detour != nil {\n\t\t\t\treturn detour\n\t\t\t}\n\t\t}\n\t\treturn nil\n\t}\n\t// Balancing and a pinned member are contradictory instructions; the explicit\n\t// one wins. Spreading traffic resumes by itself once the pin is released or\n\t// the member stops being healthy.\n\tbalancing := s.balance && s.pinnedTag == ""')

    # The Android generator intentionally supports older cores and does not emit
    # the extension option. Enforce the reserve threshold inside this core too.
    replace_once(selector,
        '\ts.pinnedFailoverFailures = options.PinnedFailoverFailures\n',
        '\ts.pinnedFailoverFailures = options.PinnedFailoverFailures\n\tif s.pinnedFailoverFailures <= 0 { s.pinnedFailoverFailures = 5 }\n')
    replace_once(selector,
        '\tpinnedFailoverFailures int\n',
        '\tpinnedFailoverFailures int\n\trecoveryUntil time.Time\n')
    replace_once(selector,
        '\tif wasSuspended {\n\t\t// Start a fresh streak',
        '\tif wasSuspended {\n\t\ts.recoveryUntil = time.Now().Add(30 * time.Second)\n\t\t// Start a fresh streak')
    replace_once(selector,
        'func (s *AutoSelector) pick(network string, tried map[string]bool) adapter.Outbound {\n',
        'func (s *AutoSelector) pick(network string, tried map[string]bool) adapter.Outbound {\n\tinterfaceDown := s.networkInterfaceDown()\n')
    replace_once(selector,
        '\t// Before the configured consecutive-probe threshold, keep traffic on the',
        '\t// An uplink outage is not a protocol failure. Preserve every protocol during recovery.\n\tif interfaceDown || s.suspended || now.Before(s.recoveryUntil) {\n\t\tif current := s.selectedFor(network); current != nil && !tried[current.Tag()] { return current }\n\t\treturn nil\n\t}\n\t// Before the configured consecutive-probe threshold, keep traffic on the')

    replace_once(selector,
        'func (s *AutoSelector) updateNetworkSelectionLocked(network string, qualified []*rankedNode, byTag map[string]*rankedNode, now time.Time) {\n',
        'func (s *AutoSelector) updateNetworkSelectionLocked(network string, qualified []*rankedNode, byTag map[string]*rankedNode, now time.Time) {\n\tif (s.suspended || now.Before(s.recoveryUntil)) && s.selectedFor(network) != nil { return }\n')

    replace_once(options,
        '\tPinnedFailoverFailures int ' + chr(96) + 'json:"pinned_failover_failures,omitempty"' + chr(96),
        '\tPinnedFailoverFailures int ' + chr(96) + 'json:"pinned_failover_failures,omitempty"' + chr(96) +
        '\n\tCellularReserve []string ' + chr(96) + 'json:"cellular_reserve,omitempty"' + chr(96))
    replace_once(selector,
        '\trecoveryUntil time.Time\n',
        '\trecoveryUntil time.Time\n\tcellularReserve map[string]bool\n')
    replace_once(selector,
        '\ts.pinnedFailoverFailures = options.PinnedFailoverFailures\n',
        '\ts.cellularReserve = make(map[string]bool, len(options.CellularReserve))\n'
        '\tfor _, tag := range options.CellularReserve {\n'
        '\t\tif common.Contains(s.tags, tag) {\n\t\t\ts.cellularReserve[tag] = true\n\t\t}\n\t}\n'
        '\ts.pinnedFailoverFailures = options.PinnedFailoverFailures\n')
    replace_once(selector,
        'if node.tier != tierHealthy {\n\t\thealth := s.members[s.pinnedTag]',
        'if len(s.cellularReserve) > 0 {\n'
        '\t\tif health := s.members[s.pinnedTag]; health != nil && health.consecutiveProbeFailures >= s.pinnedFailoverFailures {\n'
        '\t\t\treturn nil\n\t\t}\n\t}\n'
        '\tif node.tier != tierHealthy {\n\t\thealth := s.members[s.pinnedTag]')
    replace_once(selector,
        '\tqualified := applyBaselines(eligible, s.baselines, s.expected)\n',
        '\tqualified := s.qualifyCellularReserves(applyBaselines(eligible, s.baselines, s.expected), eligible)\n')
    replace_once(selector,
        'func (s *AutoSelector) refreshActiveSetLocked() {',
        '''// Keep the best healthy member of each backup tier even if expected is one.
func (s *AutoSelector) qualifyCellularReserves(qualified, eligible []*rankedNode) []*rankedNode {
	if len(s.cellularReserve) == 0 {
		return qualified
	}
	result := append([]*rankedNode(nil), qualified...)
	hasMRTT, hasRegular := false, false
	for _, node := range result {
		if node.tag == s.pinnedTag {
			continue
		}
		if s.cellularReserve[node.tag] {
			hasMRTT = true
		} else {
			hasRegular = true
		}
	}
	for _, node := range eligible {
		if node.tag == s.pinnedTag {
			continue
		}
		switch {
		case s.cellularReserve[node.tag] && !hasMRTT:
			result = append(result, node)
			hasMRTT = true
		case !s.cellularReserve[node.tag] && !hasRegular:
			result = append(result, node)
			hasRegular = true
		}
	}
	slices.SortStableFunc(result, func(left, right *rankedNode) int {
		if s.cellularReserve[left.tag] == s.cellularReserve[right.tag] {
			return 0
		}
		if s.cellularReserve[left.tag] {
			return -1
		}
		return 1
	})
	return result
}

func (s *AutoSelector) refreshActiveSetLocked() {''')
    replace_once(selector,
        '\t// Incumbent stays unless a challenger beats it by more than the tolerance.',
        '\t// Latency tolerance only applies inside the same cellular tier.\n'
        '\tif current != nil && s.cellularReserve[candidates[0].tag] != s.cellularReserve[current.Tag()] {\n'
        '\t\ts.setSelectedLocked(s.outbounds[candidates[0].tag], network, "cellular reserve priority", now, true)\n'
        '\t\treturn\n\t}\n\n'
        '\t// Incumbent stays unless a challenger beats it by more than the tolerance.')
    replace_once(selector,
        '\tif urgent || len(s.benchOrder) == 0 {\n\t\treturn batch\n\t}',
        '''	if len(s.cellularReserve) > 0 {
		// The probe budget must reach both reserves even when active_size is one.
		for _, tag := range []string{s.pinnedTag} {
			if tag != "" && !seen[tag] {
				batch = append(batch, tag)
				seen[tag] = true
			}
		}
		hasMRTT, hasRegular := false, false
		for _, node := range s.ranked {
			if node.tag == s.pinnedTag {
				continue
			}
			preferred := s.cellularReserve[node.tag]
			if preferred && !hasMRTT || !preferred && !hasRegular {
				if !seen[node.tag] {
					batch = append(batch, node.tag)
					seen[node.tag] = true
				}
				if preferred {
					hasMRTT = true
				} else {
					hasRegular = true
				}
			}
		}
	}
	if urgent || len(s.benchOrder) == 0 {
		return batch
	}''')
    replace_once(selector, '\tcellularReserve map[string]bool\n',
        '\tcellularReserve map[string]bool\n\tmobile mobileChoice\n')
    replace_once(selector, '\t\ts.pinnedTag = options.Pinned\n',
        '\t\ts.pinnedTag = options.Pinned\n\t\tif len(s.cellularReserve)>0 && !s.cellularReserve[options.Pinned] { s.mobile.primary = options.Pinned }\n')
    replace_once(selector, '\ts.pinnedTag = tag\n', '\tif !s.mobile.manual { s.mobile.automatic = s.pinnedTag }; s.mobile.manual = true\n\ts.mobile.reset()\n\ts.pinnedTag = tag\n')
    replace_once(selector, '\t\ts.pinnedTag = ""\n',
        '\t\tif s.mobile.primary == "" { s.pinnedTag = "" } else if s.mobile.manual { s.pinnedTag = s.mobile.automatic }; s.mobile.manual=false; s.mobile.reset()\n')
    replace_once(selector, '\ts.suspended = true\n', '\ts.mobile.reset()\n\ts.suspended = true\n')
    # Discard late results before outage detection and again after the
    # connectivity check, which may have allowed another round to commit.
    replace_once(selector, '\tvar succeeded, failed, localErrors int\n',
        '\ts.access.Lock()\n\tresults = s.freshResultsLocked(results, startedAt)\n\ts.access.Unlock()\n\tif len(results) == 0 { return }\n\tvar succeeded, failed, localErrors int\n')
    replace_once(selector, '\ts.access.Lock()\n\tfor _, result := range results {\n\t\thealth, loaded := s.members[result.tag]\n',
        '\ts.access.Lock()\n\tresults = s.freshResultsLocked(results, startedAt)\n\tif len(results) == 0 { s.access.Unlock(); return }\n\tfor _, result := range results {\n\t\thealth, loaded := s.members[result.tag]\n')
    replace_once(selector, '\ts.roundsCompleted++\n','\ts.compareMobileLocked(results, now)\n\ts.roundsCompleted++\n')
    replace_once(selector, '\t\tdetour := s.selectedFor(N.NetworkTCP)\n\t\tif detour == nil {\n\t\t\tcontinue\n\t\t}\n\t\tvalue, err := s.probe(detour)',
        '\t\tif batch := s.mobileBatch(time.Now()); len(batch)>0 {\n\t\t\tstarted := time.Now()\n\t\t\ts.commitRound(s.probeBatch(batch,true),started)\n\t\t\tcontinue\n\t\t}\n\t\tdetour := s.selectedFor(N.NetworkTCP)\n\t\tif detour == nil {\n\t\t\tcontinue\n\t\t}\n\t\tvalue, err := s.probe(detour)')
    replace_once(selector, 's.setSelectedLocked(pinned, network, "pinned by user", now, true)',
        'reason := "pinned by user"\n\t\t\tif s.mobile.primary != "" && !s.mobile.manual {reason = "mobile latency policy"}\n\t\t\ts.setSelectedLocked(pinned, network, reason, now, true)')
    # Fence asynchronous work at an interface reset, including successful
    # fallback dials which would otherwise move selection back to an old peer.
    replace_once(selector, '\tmobile mobileChoice\n', '\tmobile mobileChoice\n\tuplinkChangedAt time.Time\n')
    hook = 'func (s *AutoSelector) InterfaceUpdated(_ context.Context) {\n'
    replace_once(selector, hook, hook + '\ts.access.Lock()\n\ts.markUplinkLocked(time.Now())\n\ts.access.Unlock()\n')
    replace_once(selector, '\t\tvalue, err := s.probe(detour)\n\t\tnow := time.Now()',
        '\t\tstarted := time.Now()\n\t\tvalue, err := s.probe(detour)\n\t\tif canceledLocalDial(err) { continue }\n\t\tnow := time.Now()')
    for indent in ('\t\t', '\t\t\t'):
        watch = indent + 'if health, loaded := s.members[detour.Tag()]; loaded {'
        replace_once(selector, '\n' + watch, '\n' + indent +
            'if started.Before(s.uplinkChangedAt) { s.access.Unlock(); continue }\n' + watch)
    suspend = 'func (s *AutoSelector) enterSuspended(now time.Time, since time.Time) {\n\ts.access.Lock()\n'
    replace_once(selector, suspend, suspend +
        '\tif !since.IsZero() && since.Before(s.uplinkChangedAt) { s.access.Unlock(); return }\n')
    replace_once(selector, dial_result, dial_result.replace('err error)', 'err error, started time.Time)'))
    for network in ('N.NetworkName(network)', 'N.NetworkUDP'):
        pick = f'\t\tdetour := s.pick({network}, tried)'
        replace_once(selector, pick, '\t\tstarted := time.Now()\n' + pick)
        for outcome in ('nil', 'err'):
            call = f's.noteDialResult(detour, {network}, {outcome})'
            replace_once(selector, call, call[:-1] + ', started)')
    for tail in ('\t\tif health, loaded := s.members[tag]; loaded {\n\t\t\thealth.reward(now)', '\tsuspended := s.suspended'):
        indent = tail[:len(tail)-len(tail.lstrip())]
        replace_once(selector, '\n' + tail, '\n' + indent +
            'if started.Before(s.uplinkChangedAt) { s.access.Unlock(); return }\n' + tail)
    replace_once(selector, 'func (s *AutoSelector) assessOutage() {', 'func (s *AutoSelector) assessOutage(started time.Time) {')
    outages = selector.read_text()
    if outages.count('go s.assessOutage()') != 3:
        raise ValueError("Unexpected outage checks")
    selector.write_text(outages.replace('go s.assessOutage()', 'go s.assessOutage(started)'), newline="\n")
    replace_once(selector, 's.enterSuspended(time.Now(), time.Time{})', 's.enterSuspended(time.Now(), started)')
    # Invalidate pending comparisons on pin, unpin, suspend and handover.
    selector.write_text(selector.read_text().replace("s.mobile.reset()", "s.mobile.reset(); s.wifiVotes = [2]wifiVote{}"), newline="\n")
    replace_once(options, 'CellularReserve []string ', 'WifiAdaptive bool `json:"wifi_adaptive,omitempty"`\n\tCellularReserve []string ')
    replace_once(selector, 'mobile mobileChoice\n', 'mobile mobileChoice\n\twifiAdaptive bool\n\twifiVotes [2]wifiVote\n')
    replace_once(selector, 's.cellularReserve = make(', 's.wifiAdaptive = options.WifiAdaptive\n\ts.cellularReserve = make(')
    replace_once(selector, '\t// Incumbent stays unless', '''	if current != nil && s.wifiAdaptive && s.pinnedTag == "" && !s.balance && s.network != nil {
		if nic := s.network.DefaultNetworkInterface(); nic != nil && nic.Type == C.InterfaceTypeWIFI {
			index := 0
			if network == N.NetworkUDP { index = 1 }
			if tag := s.wifiVotes[index].choose(current.Tag(), candidates, s.members, now, s.uplinkChangedAt); tag != "" {
				s.setSelectedLocked(s.outbounds[tag], network, "stable Wi-Fi latency", now, false)
				return
			}
		}
	}
	// Incumbent stays unless''')
    shutil.copyfile(Path(__file__).with_name("autoselector_mobile.go"), target / "protocol/group/onlineseti_mobile.go")
    shutil.copyfile(Path(__file__).with_name("autoselector_recovery_test.go"), target / "protocol/group/onlineseti_recovery_test.go")
    subprocess.run(["go", "mod", "edit", f"-replace={MODULE}=./.qthrone/sing-box-cellular"], cwd=core, check=True)


if __name__ == "__main__":
    patch(Path(sys.argv[1]).resolve())
