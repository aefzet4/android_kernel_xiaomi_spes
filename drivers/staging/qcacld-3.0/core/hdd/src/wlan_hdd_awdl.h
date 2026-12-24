/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * Concurrent AWDL controller for awdlmon0 + NDI vdev.
 * OnePlus 7 Pro (guacamole / WCN3998) qcacld-3.0 4.14 LL datapath port of
 * the SM8750 peach_v2 controller. Included by core/hdd/src/wlan_hdd_main.c.
 */
#ifndef _WLAN_HDD_AWDL_H_
#define _WLAN_HDD_AWDL_H_

#include <linux/moduleparam.h>
#include <linux/etherdevice.h>
#include <linux/rtnetlink.h>
#include "wlan_awdl_api.h"

static DEFINE_MUTEX(hdd_awdl_lock);
static struct hdd_adapter *hdd_awdl_ndi_adapter;
static struct hdd_adapter *hdd_awdl_mon_adapter;
static bool hdd_awdl_enabled;
static bool hdd_awdl_mon_borrowed;
static bool hdd_awdl_mon_flags_owned;
static bool hdd_awdl_p2p_pruned;
static uint32_t hdd_awdl_freq_mhz = 2437; /* Default AWDL social channel 6 (2.4 GHz DBS with 5 GHz STA) */
static uint8_t hdd_awdl_mac_addr[ETH_ALEN] = { 0x02, 0x17, 0xf2, 0x60, 0x00, 0x02 };
static bool hdd_awdl_sta_regular_rx = true;
static bool hdd_awdl_mo_data_rx = true;
static bool hdd_awdl_mon_ring;
static int hdd_awdl_open_bits;
static bool hdd_awdl_arm_at_enable = true;
static bool hdd_awdl_mon_vdev;

module_param_named(awdl_sta_regular_rx, hdd_awdl_sta_regular_rx, bool, 0644);
MODULE_PARM_DESC(awdl_sta_regular_rx,
		 "Preserve wlan0 STA HOST_BUF RXDMA offsets with concurrent awdlmon0 (default 1)");
module_param_named(awdl_mo_data_rx, hdd_awdl_mo_data_rx, bool, 0644);
MODULE_PARM_DESC(awdl_mo_data_rx,
		 "Enable MO Data filter on AWDL LMAC for unassociated AWDL QoS Data RX (default 1)");
module_param_named(awdl_mon_ring, hdd_awdl_mon_ring, bool, 0644);
MODULE_PARM_DESC(awdl_mon_ring,
		 "Arm HTT rx ring monitor delivery flags at HTT attach (load-time, pktlog-style; required for concurrent AWDL RX)");
module_param_named(awdl_open_bits, hdd_awdl_open_bits, int, 0644);
MODULE_PARM_DESC(awdl_open_bits,
		 "mon-open hook mask: bit0=monitor vdev channel sync (legacy awdl_mon_vdev=1 mode), bit1=arm TX bridge + RX MAC filter at ifup (default 0)");
module_param_named(awdl_arm_at_enable, hdd_awdl_arm_at_enable, bool, 0644);
MODULE_PARM_DESC(awdl_arm_at_enable,
		 "Arm TX bridge + RX MAC filter at awdl_enable=1 without awdlmon0 ifup (default 1)");
module_param_named(awdl_mon_vdev, hdd_awdl_mon_vdev, bool, 0644);
MODULE_PARM_DESC(awdl_mon_vdev,
		 "Legacy mode: create a FW monitor vdev + SME session at awdlmon0 ifup (v6 behavior; its OTHER_BSS mgmt-rx flood exhausts FW every ~200-270 delivered frames, default 0 = vdevless)");

bool hdd_awdl_mon_coexist_owned(void)
{
	/* Lifecycle claim: awdl_enable=1 owns the monitor adapter lifecycle
	 * (__hdd_mon_open vdev start, monitor channel setting), independent
	 * of the HTT ring monitor dispatch state - ring-off runs (radiotap
	 * synthesis from WMI mgmt RX) keep this true. */
	return READ_ONCE(hdd_awdl_enabled);
}

bool hdd_awdl_mon_vdevless(void)
{
	/* v7 default (awdl_mon_vdev=0): awdlmon0 is a plain AF_PACKET
	 * capture/TX handle with no FW monitor vdev and no SME monitor
	 * session.  RX comes from the WMI mgmt-rx fwd hook (p2p MAC RX
	 * filter armed on the NDI vdev), TX from the mgmt-TX bridge. */
	return !READ_ONCE(hdd_awdl_mon_vdev);
}

bool hdd_awdl_mon_ring_dispatch(void)
{
	/* HTT LL ring monitor dispatch: only when the ring monitor delivery
	 * flags were armed at load (awdl_mon_ring=1) AND awdl is enabled.
	 * Never true in ring-off runs, so unknown-peer rx indications keep
	 * the stock pop path. */
	return READ_ONCE(hdd_awdl_enabled) &&
	       READ_ONCE(hdd_awdl_mon_flags_owned);
}

bool hdd_awdl_mon_regular_rx(void)
{
	return READ_ONCE(hdd_awdl_sta_regular_rx) &&
	       hdd_awdl_mon_ring_dispatch();
}

bool hdd_awdl_mon_mo_data_rx(void)
{
	return READ_ONCE(hdd_awdl_mo_data_rx) &&
	       hdd_awdl_mon_ring_dispatch();
}

bool hdd_awdl_mon_ring_armed(void)
{
	return READ_ONCE(hdd_awdl_mon_ring);
}

uint32_t hdd_awdl_get_ndi_freq(void)
{
	return READ_ONCE(hdd_awdl_freq_mhz);
}

uint8_t hdd_awdl_mon_vdev_id(void)
{
	struct hdd_adapter *mon = READ_ONCE(hdd_awdl_mon_adapter);

	if (!mon)
		return WLAN_UMAC_VDEV_ID_MAX;

	return mon->vdev_id;
}

static uint32_t hdd_awdl_normalize_freq(uint32_t val)
{
	switch (val) {
	case 6:   return 2437;
	case 44:  return 5220;
	case 149: return 5745;
	default:
		if ((val >= 2412 && val <= 2484) ||
		    (val >= 5180 && val <= 5885))
			return val;
		return 0;
	}
}

/*
 * LL datapath replacement for the 5.x DP monitor filter config
 * (ucfg_dp_set_mon_conf_flags / CDP_MONITOR_FLAG_OTHER_BSS): genoa FW
 * only accepts the HTT rx ring monitor delivery flags in the single
 * RX_RING_CFG message sent at HTT attach - a live re-send crashes the
 * firmware - so they are armed at load time via the awdl_mon_ring
 * module parameter (pktlog-style init-time decision, read in
 * htt_h2t_rx_ring_cfg_msg_ll()). These functions only track the
 * runtime dispatch state for ol_rx_in_order_indication_handler().
 */
static int hdd_awdl_set_other_bss_flags(struct hdd_context *hdd_ctx)
{
	if (hdd_awdl_mon_flags_owned)
		return 0;

	if (!hdd_awdl_mon_ring) {
		pr_warn("AWDLMON: awdl_mon_ring not armed at load - HTT ring monitor dispatch stays off (WMI mgmt RX synthesis only)\n");
		return 0;
	}

	WRITE_ONCE(hdd_awdl_mon_flags_owned, true);
	pr_info("AWDLMON: LL rx monitor dispatch enabled (ring flags armed at load)\n");
	return 0;
}

static void hdd_awdl_restore_other_bss_flags(struct hdd_context *hdd_ctx)
{
	if (!hdd_awdl_mon_flags_owned)
		return;

	WRITE_ONCE(hdd_awdl_mon_flags_owned, false);
	pr_info("AWDLMON: LL rx monitor dispatch disabled (ring flags stay until reload)\n");
}

static int hdd_awdl_arm_tx_and_filter(struct hdd_adapter *mon_adapter)
{
	struct hdd_adapter *ndi = hdd_awdl_ndi_adapter;
	struct wlan_objmgr_vdev *ndi_vdev;
	uint32_t freq = READ_ONCE(hdd_awdl_freq_mhz);
	uint8_t ndi_vdev_id;
	int ret;

	if (!ndi || !mon_adapter || !mon_adapter->dev)
		return -ENODEV;

	/* 4.14: the adapter owns its objmgr vdev for its whole lifetime
	 * (set in hdd_vdev_create, cleared in hdd_vdev_destroy), so no
	 * user-reference is needed here. */
	ndi_vdev = ndi->vdev;
	if (!ndi_vdev)
		return -ENODEV;
	ndi_vdev_id = wlan_vdev_get_id(ndi_vdev);

	ret = wma_awdl_bridge_start(ndi_vdev, mon_adapter->dev, (uint16_t)freq);
	if (ret)
		return ret;

	ret = wma_awdl_rx_filter_arm(ndi_vdev_id,
				     hdd_awdl_mon_borrowed ? hdd_awdl_mac_addr :
							     mon_adapter->mac_addr.bytes,
				     (uint16_t)freq);
	if (ret)
		pr_warn("AWDL: rx mac filter arm returned %d (continuing)\n", ret);
	return 0;
}

static netdev_tx_t hdd_awdl_mon_xmit(struct sk_buff *skb,
				     struct net_device *dev)
{
	struct hdd_adapter *adapter = WLAN_HDD_GET_PRIV_PTR(dev);

	if (adapter && adapter == READ_ONCE(hdd_awdl_mon_adapter))
		return wma_awdl_bridge_xmit(skb, dev);

	dev_kfree_skb_any(skb);
	return NETDEV_TX_OK;
}

/* Keep the dynamic_mac_list in sync whenever awdlmon0's MAC changes so
 * wlan_hdd_release_intf_addr() releases its slot on teardown instead of
 * leaking pool entries across awdl_enable toggle cycles.
 */
static void hdd_awdl_update_mon_mac(struct hdd_context *hdd_ctx,
				    struct hdd_adapter *mon,
				    const uint8_t *new_mac)
{
	struct qdf_mac_addr mac_addr;

	if (!hdd_ctx || !mon || !new_mac)
		return;

	qdf_mem_copy(mac_addr.bytes, new_mac, ETH_ALEN);
	if (qdf_mem_cmp(mon->mac_addr.bytes, mac_addr.bytes, ETH_ALEN)) {
		hdd_update_dynamic_mac(hdd_ctx, &mon->mac_addr, &mac_addr);
		qdf_mem_copy(mon->mac_addr.bytes, mac_addr.bytes, ETH_ALEN);
	}
	memcpy(mon->dev->dev_addr, mac_addr.bytes, ETH_ALEN);
}

static int hdd_awdl_mon_set_mac(struct net_device *dev, void *addr)
{
	struct hdd_adapter *adapter = WLAN_HDD_GET_PRIV_PTR(dev);
	struct hdd_adapter *existing;
	struct hdd_context *hdd_ctx;
	struct sockaddr *sa = addr;
	uint8_t *new_mac;

	if (!adapter || !sa)
		return -EINVAL;
	hdd_ctx = WLAN_HDD_GET_CTX(adapter);
	if (!hdd_ctx)
		return -ENODEV;
	new_mac = (uint8_t *)sa->sa_data;
	if (!is_valid_ether_addr(new_mac))
		return -EADDRNOTAVAIL;

	existing = hdd_get_adapter_by_macaddr(hdd_ctx, new_mac);
	if (existing && existing != adapter)
		return -EADDRINUSE;

	hdd_awdl_update_mon_mac(hdd_ctx, adapter, new_mac);
	qdf_mem_copy(hdd_awdl_mac_addr, new_mac, ETH_ALEN);

	if (adapter == READ_ONCE(hdd_awdl_mon_adapter) &&
	    hdd_awdl_ndi_adapter &&
	    test_bit(DEVICE_IFACE_OPENED, &adapter->event_flags)) {
		wma_awdl_rx_filter_arm(hdd_awdl_ndi_adapter->vdev_id,
				       new_mac,
				       (uint16_t)READ_ONCE(hdd_awdl_freq_mhz));
	}
	pr_info("AWDL: updated %s mac=%pM\n", dev->name, new_mac);
	return 0;
}

/* Called from __hdd_mon_open() after hdd_enable_monitor_mode() succeeds
 * (the monitor vdev is already started by then). */
static void hdd_awdl_on_mon_open(struct hdd_adapter *adapter)
{
	struct hdd_station_ctx *sta_ctx;
	struct hdd_mon_set_ch_info *ch_info;
	uint32_t freq;
	int ret;

	if (!adapter || adapter != READ_ONCE(hdd_awdl_mon_adapter))
		return;

	/* Restore 8192 MTU after hdd_mon_mode_ether_setup() resets it to 1500 */
	if (adapter->dev)
		adapter->dev->mtu = 8192;

	if (hdd_awdl_mon_borrowed) {
		netif_carrier_on(adapter->dev);
		netif_tx_wake_all_queues(adapter->dev);
		return;
	}

	/* 4.14: no per-deflink monitor ctx — the station ctx ch_info is the
	 * caller-pre-set contract of wlan_hdd_set_mon_chan() (see
	 * hdd_mon_select_cbmode()). */
	freq = READ_ONCE(hdd_awdl_freq_mhz);
	sta_ctx = WLAN_HDD_GET_STATION_CTX_PTR(adapter);
	ch_info = &sta_ctx->ch_info;
	ch_info->freq = freq;
	ch_info->channel_width = CH_WIDTH_20MHZ;
	ch_info->cb_mode = CH_WIDTH_20MHZ;
	ch_info->phy_mode = hdd_cfg_xlate_to_csr_phy_mode(eHDD_DOT11_MODE_11n);
	if (hdd_awdl_open_bits & 0x1) {
		ret = wlan_hdd_set_mon_chan(adapter, freq, CH_WIDTH_20MHZ);
		if (ret)
			pr_err("AWDL: initial set_mon_chan freq=%u failed (%d)\n",
			       freq, ret);
	}

	if (hdd_awdl_open_bits & 0x2) {
		ret = hdd_awdl_arm_tx_and_filter(adapter);
		if (ret)
			pr_err("AWDL: arm TX bridge failed (%d)\n", ret);
	}

	set_bit(DEVICE_IFACE_OPENED, &adapter->event_flags);
	netif_carrier_on(adapter->dev);
	netif_tx_wake_all_queues(adapter->dev);
	pr_info("AWDL: %s UP on freq=%u MHz mac=%pM\n",
		adapter->dev->name, freq, adapter->mac_addr.bytes);
}

/* Called from __hdd_stop() before hdd_stop_adapter() for the monitor dev.
 * NOTE: Do NOT tear the vdev down here — hdd_stop_adapter()'s monitor case
 * already runs sme_delete_mon_session() + hdd_vdev_destroy().
 */
static void hdd_awdl_on_mon_stop(struct hdd_adapter *adapter)
{
	if (!adapter || adapter != READ_ONCE(hdd_awdl_mon_adapter))
		return;

	if (hdd_awdl_mon_borrowed)
		return;

	/* v7: when armed at awdl_enable=1 (default), a plain awdlmon0 ifdown
	 * must not stop RX synthesis - the bridge/filter lifecycle belongs
	 * to awdl_enable (hdd_awdl_teardown_locked() stops the bridge itself
	 * on disable).  Only the legacy ifup-armed mode (open_bits bit1)
	 * stops it here. */
	if (hdd_awdl_open_bits & 0x2)
		wma_awdl_bridge_stop();
	pr_info("AWDL: %s stopped\n", adapter->dev->name);
}

/* Called from wlan_hdd_set_mon_chan() after monitor channel switch succeeds. */
static void hdd_awdl_on_mon_chan(struct hdd_adapter *adapter, uint32_t freq)
{
	if (!adapter || adapter != READ_ONCE(hdd_awdl_mon_adapter) || !freq)
		return;

	WRITE_ONCE(hdd_awdl_freq_mhz, freq);
	wma_awdl_bridge_set_freq((uint16_t)freq);
	if (hdd_awdl_ndi_adapter) {
		wma_awdl_rx_filter_arm(hdd_awdl_ndi_adapter->vdev_id,
				       adapter->mac_addr.bytes, (uint16_t)freq);
	}
	/* The SME/policy-mgr SCC restart path drops the monitor netdev
	 * carrier (wlan_hdd_netif_queue_control) when it restarts the vdev
	 * after a STA roam, and nothing brings it back in coexist mode
	 * (v5: NO-CARRIER after the mid-dwell roam while RX synthesis kept
	 * working).  AF_PACKET delivery does not need carrier, but TX via
	 * the netdev qdisc stalls without it - re-assert on every sync. */
	if (adapter->dev && netif_running(adapter->dev) &&
	    !netif_carrier_ok(adapter->dev)) {
		netif_carrier_on(adapter->dev);
		netif_tx_wake_all_queues(adapter->dev);
		pr_info("AWDL: re-asserted carrier on %s\n",
			adapter->dev->name);
	}
	pr_info("AWDL: synced channel freq=%u MHz\n", freq);
}

/* Mirror the stock hdd_mon_rx_packet_cbk() adapter-counter idiom: the
 * monitor netdev's ndo_get_stats is hdd_get_stats(), which reports
 * adapter->stats, not dev->stats.  Account synthesized RX frames on the
 * adapter so "ip -s link show awdlmon0" reports them (v5 read 0 with
 * 727 frames forwarded).  Called from wma_awdl_mon_rx_fwd(). */
void hdd_awdl_mon_rx_account(uint32_t len)
{
	struct hdd_adapter *adapter = READ_ONCE(hdd_awdl_mon_adapter);

	if (!adapter || !adapter->dev)
		return;

	adapter->stats.rx_packets++;
	adapter->stats.rx_bytes += len;
}

/*
 * Create the concurrent awdlmon0 monitor adapter. Adapted from the
 * PKT_CAPTURE-only wlan_hdd_add_monitor_check(): prune the P2P adapters to
 * free vdev/MAC slots, then open a QDF_MONITOR_MODE adapter. The monitor
 * vdev itself is created from __hdd_mon_open() when the interface is
 * brought up (hdd_start_adapter -> hdd_vdev_create).
 */
static int hdd_awdl_open_mon_adapter(struct hdd_context *hdd_ctx,
				     struct hdd_adapter **out_adapter,
				     const char *name, bool rtnl_held)
{
	struct hdd_adapter *mon_adapter;
	uint8_t *mac_addr;
	uint32_t mode;
	uint8_t num_open_session = 0;

	if (QDF_STATUS_SUCCESS != policy_mgr_mode_specific_num_open_sessions(
					hdd_ctx->psoc, QDF_MONITOR_MODE,
					&num_open_session))
		return -EINVAL;
	if (num_open_session) {
		pr_err("AWDL: monitor mode already exists, only one is possible\n");
		return -EBUSY;
	}

	/* SoftAP concurrency is not supported (mutually exclusive with the
	 * AWDL monitor vdev). */
	if (QDF_STATUS_SUCCESS != policy_mgr_mode_specific_num_open_sessions(
					hdd_ctx->psoc, QDF_SAP_MODE,
					&num_open_session))
		return -EINVAL;
	if (num_open_session) {
		pr_err("AWDL: cannot add monitor mode, due to SAP concurrency\n");
		return -EINVAL;
	}

	/* delete p2p interfaces (restored on teardown via
	 * hdd_open_p2p_interface) */
	for (mode = QDF_P2P_CLIENT_MODE; mode <= QDF_P2P_DEVICE_MODE; mode++) {
		struct hdd_adapter *adapter;

		if (mode == QDF_FTM_MODE ||
		    mode == QDF_MONITOR_MODE ||
		    mode == QDF_IBSS_MODE)
			continue;

		adapter = hdd_get_adapter(hdd_ctx, mode);
		if (adapter) {
			struct osif_vdev_sync *vdev_sync;

			vdev_sync = osif_vdev_sync_unregister(adapter->dev);
			if (vdev_sync)
				osif_vdev_sync_wait_for_ops(vdev_sync);

			wlan_hdd_release_intf_addr(hdd_ctx,
						   adapter->mac_addr.bytes);
			hdd_stop_adapter(hdd_ctx, adapter);
			hdd_deinit_adapter(hdd_ctx, adapter, true);
			hdd_close_adapter(hdd_ctx, adapter, rtnl_held);

			if (vdev_sync)
				osif_vdev_sync_destroy(vdev_sync);
			hdd_awdl_p2p_pruned = true;
		}
	}

	mac_addr = wlan_hdd_get_intf_addr(hdd_ctx, QDF_MONITOR_MODE);
	if (!mac_addr) {
		pr_err("AWDL: get intf address failed\n");
		return -EINVAL;
	}

	mon_adapter = hdd_open_adapter(hdd_ctx, QDF_MONITOR_MODE, name,
				       mac_addr, NET_NAME_UNKNOWN, rtnl_held);
	if (!mon_adapter) {
		wlan_hdd_release_intf_addr(hdd_ctx, mac_addr);
		pr_err("AWDL: hdd_open_adapter failed\n");
		return -EINVAL;
	}

	/* 4.14: hdd_open_adapter() -> hdd_set_station_ops() only assigns the
	 * monitor netdev ops in dedicated QDF_GLOBAL_MONITOR_MODE; in coexist
	 * con_mode the netdev gets the station ops instead (station ndo_open,
	 * no hdd_set_mon_rx_cb(), no AWDL xmit bridge - v2 load test). Force
	 * the monitor ops here: rtnl is held and the netdev has not been
	 * opened yet. */
	mon_adapter->dev->netdev_ops = &wlan_mon_drv_ops;

	*out_adapter = mon_adapter;
	return 0;
}

static int hdd_awdl_teardown_locked(struct hdd_context *hdd_ctx)
{
	struct hdd_adapter *mon = hdd_awdl_mon_adapter;
	struct hdd_adapter *ndi = hdd_awdl_ndi_adapter;
	struct osif_vdev_sync *sync;
	struct qdf_mac_addr mon_mac;
	bool need_rtnl;
	int ret;

	wma_awdl_bridge_stop();

	if (hdd_awdl_mon_borrowed) {
		WRITE_ONCE(hdd_awdl_mon_adapter, NULL);
		hdd_awdl_mon_borrowed = false;
		mon = NULL;
	}

	need_rtnl = mon != NULL;
	if (need_rtnl)
		rtnl_lock();

	if (mon) {
		mon->delete_in_progress = true;
		qdf_copy_macaddr(&mon_mac, &mon->mac_addr);

		/* Full stock stop: dev_close() clears IFF_UP and
		 * __LINK_STATE_START before ndo_stop, so async users
		 * (scan-done, policy-mgr, mgmt-rx) stop touching the
		 * monitor vdev while it is deleted.  __hdd_stop() runs
		 * hdd_awdl_on_mon_stop() -> hdd_stop_adapter() monitor
		 * case (scan abort + sme_delete_mon_session() +
		 * hdd_vdev_destroy()) -> hdd_deinit_adapter().  The
		 * vdev sync is still registered so the hdd_stop()
		 * wrapper can take its transaction; v5 called
		 * hdd_stop_adapter() directly on the administratively-UP
		 * netdev and skipped all of this. */
		if (mon->dev->flags & IFF_UP) {
			dev_close(mon->dev);
		} else {
			hdd_stop_adapter(hdd_ctx, mon);
			hdd_deinit_adapter(hdd_ctx, mon, true);
		}
		WRITE_ONCE(hdd_awdl_mon_adapter, NULL);

		/* Protect close/unregister against in-flight netdev ops. */
		ret = osif_vdev_sync_trans_start_wait(mon->dev, &sync);
		if (!ret) {
			osif_vdev_sync_unregister(mon->dev);
			osif_vdev_sync_wait_for_ops(sync);
			hdd_close_adapter(hdd_ctx, mon, true);
			wlan_hdd_release_intf_addr(hdd_ctx, mon_mac.bytes);
			osif_vdev_sync_trans_stop(sync);
			osif_vdev_sync_destroy(sync);
		} else {
			pr_warn("AWDL: mon sync_trans_start_wait failed (%d)\n",
				ret);
			hdd_close_adapter(hdd_ctx, mon, true);
			wlan_hdd_release_intf_addr(hdd_ctx, mon_mac.bytes);
		}
	}

	if (need_rtnl)
		rtnl_unlock();

	hdd_awdl_restore_other_bss_flags(hdd_ctx);

	if (ndi) {
		hdd_awdl_ndi_adapter = NULL;
		hdd_awdl_ndi_destroy(hdd_ctx, ndi);
	}

	/* Restore the P2P interfaces pruned at setup (wlan_hdd_del_monitor
	 * pattern) only AFTER the NDI vdev is destroyed.  v5 recreated
	 * p2p0 between the monitor and NDI deletes; it immediately reused
	 * the freed monitor vdev id 2 while still not in the Created
	 * state, and NDI-delete/scan softirq processing hit it right
	 * before the FW asserted (191048.841/849). */
	if (hdd_awdl_p2p_pruned) {
		hdd_awdl_p2p_pruned = false;
		rtnl_lock();
		hdd_open_p2p_interface(hdd_ctx);
		rtnl_unlock();
	}

	hdd_awdl_enabled = false;
	pr_info("AWDL: disabled\n");
	return 0;
}

static int hdd_awdl_setup_locked(struct hdd_context *hdd_ctx)
{
	struct hdd_adapter *ndi = NULL, *mon = NULL;
	struct osif_vdev_sync *sync;
	uint8_t ndi_mac[ETH_ALEN];
	uint32_t freq = READ_ONCE(hdd_awdl_freq_mhz);
	int ret;

	if (hdd_awdl_enabled)
		return 0;

	ret = wlan_hdd_validate_context(hdd_ctx);
	if (ret)
		return ret;

	/* Exclusive con_mode=4 (QDF_GLOBAL_MONITOR_MODE) dual-mode path:
	 * borrow the existing wlan0 monitor adapter for RX + TX entry while
	 * creating awdlndi0 as the NDI TX bridge and HW ACK anchor. */
	if (cds_get_conparam() == QDF_GLOBAL_MONITOR_MODE) {
		mon = hdd_get_adapter(hdd_ctx, QDF_MONITOR_MODE);
		if (!mon || !mon->dev) {
			pr_err("AWDL: con_mode=4 monitor adapter not found\n");
			return -ENODEV;
		}
		memcpy(ndi_mac, hdd_awdl_mac_addr, ETH_ALEN);
		ndi_mac[0] = (ndi_mac[0] | 0x02) & 0xfe;
		ndi_mac[4] ^= 0x80;
		ret = hdd_awdl_ndi_create(hdd_ctx, "awdlndi0", ndi_mac,
					  freq, &ndi);
		if (ret) {
			pr_err("AWDL: con_mode=4 NDI create/start failed (%d)\n", ret);
			return ret;
		}
		hdd_awdl_ndi_adapter = ndi;
		hdd_awdl_mon_borrowed = true;
		WRITE_ONCE(hdd_awdl_mon_adapter, mon);
		hdd_awdl_enabled = true;
		ret = hdd_awdl_arm_tx_and_filter(mon);
		if (ret) {
			pr_err("AWDL: con_mode=4 arm TX bridge failed (%d)\n", ret);
			hdd_awdl_teardown_locked(hdd_ctx);
			return ret;
		}
		mon->dev->max_mtu = 8192;
		mon->dev->mtu = 8192;
		netif_carrier_on(mon->dev);
		netif_tx_wake_all_queues(mon->dev);
		pr_info("AWDL: ready (con_mode=4 borrowed mon=%s ndi=%s ndi_vdev=%u freq=%u mac=%pM)\n",
			mon->dev->name, ndi->dev->name, ndi->vdev_id,
			freq, hdd_awdl_mac_addr);
		return 0;
	}

	/* 1. Create and start concurrent NDI vdev (WMI_VDEV_TYPE_NDI=7).
	 * Use a distinct locally-administered MAC for NDI's SME session so
	 * awdlmon0 can own hdd_awdl_mac_addr without duplicate-session reject.
	 */
	memcpy(ndi_mac, hdd_awdl_mac_addr, ETH_ALEN);
	ndi_mac[0] = (ndi_mac[0] | 0x02) & 0xfe;
	ndi_mac[4] ^= 0x80;
	ret = hdd_awdl_ndi_create(hdd_ctx, "awdlndi0", ndi_mac,
				  freq, &ndi);
	if (ret) {
		pr_err("AWDL: NDI create/start failed (%d)\n", ret);
		return ret;
	}
	hdd_awdl_ndi_adapter = ndi;

	/* 2. Enable OTHER_BSS monitor flag while preserving STA HOST_BUF */
	ret = hdd_awdl_set_other_bss_flags(hdd_ctx);
	if (ret)
		goto fail;

	/* 3. Create concurrent raw radiotap monitor netdev awdlmon0 (no STA disconnect) */
	rtnl_lock();
	ret = osif_vdev_sync_create_and_trans(wiphy_dev(hdd_ctx->wiphy), &sync);
	if (ret) {
		rtnl_unlock();
		goto fail;
	}
	ret = hdd_awdl_open_mon_adapter(hdd_ctx, &mon, "awdlmon0", true);
	if (ret) {
		osif_vdev_sync_trans_stop(sync);
		osif_vdev_sync_destroy(sync);
		rtnl_unlock();
		goto fail;
	}
	osif_vdev_sync_register(mon->dev, sync);
	osif_vdev_sync_trans_stop(sync);

	{
		struct hdd_adapter *existing =
			hdd_get_adapter_by_macaddr(hdd_ctx, hdd_awdl_mac_addr);

		if (existing && existing != mon) {
			WRITE_ONCE(hdd_awdl_mon_adapter, mon);
			rtnl_unlock();
			pr_err("AWDL: mac=%pM already in use by %s\n",
			       hdd_awdl_mac_addr, existing->dev->name);
			ret = -EADDRINUSE;
			goto fail;
		}
	}
	hdd_awdl_update_mon_mac(hdd_ctx, mon, hdd_awdl_mac_addr);
	mon->dev->max_mtu = 8192;
	mon->dev->mtu = 8192;
	WRITE_ONCE(hdd_awdl_mon_adapter, mon);
	rtnl_unlock();

	hdd_awdl_enabled = true;
	pr_info("AWDL: ready mon=%s ndi=%s ndi_vdev=%u freq=%u mac=%pM ndi_mac=%pM (bring up with: ip link set %s up)\n",
		mon->dev->name, ndi->dev->name, ndi->vdev_id,
		freq, hdd_awdl_mac_addr, ndi_mac, mon->dev->name);

	/* No-monitor-vdev mode: arm the TX bridge + RX MAC filter right
	 * here - works without ever bringing awdlmon0 up (no monitor vdev,
	 * no mon session). Teardown clears both via wma_awdl_bridge_stop()
	 * in hdd_awdl_teardown_locked(). */
	if (hdd_awdl_arm_at_enable) {
		ret = hdd_awdl_arm_tx_and_filter(mon);
		if (ret)
			pr_err("AWDL: arm-at-enable bridge/filter failed (%d)\n",
			       ret);
	}
	return 0;

fail:
	hdd_awdl_teardown_locked(hdd_ctx);
	return ret;
}

static void hdd_awdl_on_driver_exit(struct hdd_context *hdd_ctx)
{
	mutex_lock(&hdd_awdl_lock);
	if (hdd_awdl_enabled || hdd_awdl_mon_adapter || hdd_awdl_ndi_adapter)
		hdd_awdl_teardown_locked(hdd_ctx);
	mutex_unlock(&hdd_awdl_lock);
}

/* Module parameter: awdl_enable (0/1) */
static int hdd_awdl_enable_set(const char *val, const struct kernel_param *kp)
{
	struct hdd_context *hdd_ctx = cds_get_context(QDF_MODULE_ID_HDD);
	bool enable;
	int ret;

	(void)kp;
	ret = kstrtobool(val, &enable);
	if (ret)
		return ret;
	if (!hdd_ctx)
		return -ENODEV;

	mutex_lock(&hdd_awdl_lock);
	ret = enable ? hdd_awdl_setup_locked(hdd_ctx)
		     : hdd_awdl_teardown_locked(hdd_ctx);
	mutex_unlock(&hdd_awdl_lock);
	return ret;
}

static int hdd_awdl_enable_get(char *buf, const struct kernel_param *kp)
{
	(void)kp;
	return scnprintf(buf, 16, "%u\n", READ_ONCE(hdd_awdl_enabled) ? 1 : 0);
}
static const struct kernel_param_ops hdd_awdl_enable_ops = {
	.set = hdd_awdl_enable_set, .get = hdd_awdl_enable_get,
};
module_param_cb(awdl_enable, &hdd_awdl_enable_ops, NULL, 0644);
MODULE_PARM_DESC(awdl_enable, "Enable/disable concurrent AWDL NDI + awdlmon0 interface (0/1)");

/* Module parameter: awdl_freq (MHz or channel 6/44/149) */
static int hdd_awdl_freq_set(const char *val, const struct kernel_param *kp)
{
	unsigned int raw;
	uint32_t freq;
	struct hdd_adapter *mon;
	struct osif_vdev_sync *sync;
	int ret;

	(void)kp;
	ret = kstrtouint(val, 0, &raw);
	if (ret)
		return ret;
	freq = hdd_awdl_normalize_freq(raw);
	if (!freq)
		return -EINVAL;

	mutex_lock(&hdd_awdl_lock);
	WRITE_ONCE(hdd_awdl_freq_mhz, freq);
	mon = hdd_awdl_mon_adapter;
	if (mon && (hdd_awdl_mon_vdevless() || hdd_awdl_mon_borrowed) &&
	    hdd_awdl_ndi_adapter && READ_ONCE(hdd_awdl_enabled)) {
		/* v7 vdevless or con_mode=4 borrowed: no coexist monitor vdev
		 * to retune - move the mgmt-TX bridge and re-arm the p2p MAC
		 * RX filter on the NDI vdev at the new frequency. */
		wma_awdl_bridge_set_freq((uint16_t)freq);
		wma_awdl_rx_filter_arm(hdd_awdl_ndi_adapter->vdev_id,
				       hdd_awdl_mon_borrowed ? hdd_awdl_mac_addr :
							       mon->mac_addr.bytes,
				       (uint16_t)freq);
		mutex_unlock(&hdd_awdl_lock);
		return 0;
	}
	if (mon && test_bit(DEVICE_IFACE_OPENED, &mon->event_flags)) {
		ret = osif_vdev_sync_trans_start_wait(mon->dev, &sync);
		if (!ret) {
			struct hdd_station_ctx *sta_ctx =
				WLAN_HDD_GET_STATION_CTX_PTR(mon);
			struct hdd_mon_set_ch_info *ch_info =
				&sta_ctx->ch_info;

			ch_info->freq = freq;
			ch_info->channel_width = CH_WIDTH_20MHZ;
			ch_info->phy_mode =
				hdd_cfg_xlate_to_csr_phy_mode(
					eHDD_DOT11_MODE_11n);
			ret = wlan_hdd_set_mon_chan(mon, freq,
						    CH_WIDTH_20MHZ);
			osif_vdev_sync_trans_stop(sync);
		}
	}
	mutex_unlock(&hdd_awdl_lock);
	return ret;
}

static int hdd_awdl_freq_get(char *buf, const struct kernel_param *kp)
{
	(void)kp;
	return scnprintf(buf, 32, "%u\n", READ_ONCE(hdd_awdl_freq_mhz));
}
static const struct kernel_param_ops hdd_awdl_freq_ops = {
	.set = hdd_awdl_freq_set, .get = hdd_awdl_freq_get,
};
module_param_cb(awdl_freq, &hdd_awdl_freq_ops, NULL, 0644);
MODULE_PARM_DESC(awdl_freq, "AWDL operating frequency in MHz (or social channel 6/44/149, default 5745)");

/* Module parameter: awdl_mac (xx:xx:xx:xx:xx:xx) */
static int hdd_awdl_mac_set(const char *val, const struct kernel_param *kp)
{
	uint8_t mac[ETH_ALEN];
	char tmp[32];
	struct hdd_adapter *mon;

	(void)kp;
	strscpy(tmp, val, sizeof(tmp));
	if (!mac_pton(strim(tmp), mac) || !is_valid_ether_addr(mac))
		return -EINVAL;

	mutex_lock(&hdd_awdl_lock);
	mon = hdd_awdl_mon_adapter;
	if (mon) {
		struct hdd_context *hdd_ctx = WLAN_HDD_GET_CTX(mon);
		struct hdd_adapter *existing;

		rtnl_lock();
		existing = hdd_ctx ? hdd_get_adapter_by_macaddr(hdd_ctx, mac) : NULL;
		if (existing && existing != mon) {
			rtnl_unlock();
			mutex_unlock(&hdd_awdl_lock);
			return -EADDRINUSE;
		}
		memcpy(hdd_awdl_mac_addr, mac, ETH_ALEN);
		hdd_awdl_update_mon_mac(hdd_ctx, mon, mac);
		rtnl_unlock();
		if (hdd_awdl_ndi_adapter &&
		    test_bit(DEVICE_IFACE_OPENED, &mon->event_flags))
			wma_awdl_rx_filter_arm(hdd_awdl_ndi_adapter->vdev_id,
					       mac,
					       (uint16_t)READ_ONCE(hdd_awdl_freq_mhz));
	} else {
		memcpy(hdd_awdl_mac_addr, mac, ETH_ALEN);
	}
	mutex_unlock(&hdd_awdl_lock);
	return 0;
}

static int hdd_awdl_mac_get(char *buf, const struct kernel_param *kp)
{
	(void)kp;
	return scnprintf(buf, 32, "%pM\n", hdd_awdl_mac_addr);
}
static const struct kernel_param_ops hdd_awdl_mac_ops = {
	.set = hdd_awdl_mac_set, .get = hdd_awdl_mac_get,
};
module_param_cb(awdl_mac, &hdd_awdl_mac_ops, NULL, 0644);
MODULE_PARM_DESC(awdl_mac, "AWDL interface and RX MAC filter address (xx:xx:xx:xx:xx:xx)");

/* Read-only combined status */
static int hdd_awdl_status_get(char *buf, const struct kernel_param *kp)
{
	char stats[224];
	const char *mon_name = "none";
	int mon_vdev = -1, ndi_vdev = -1;
	bool mon_up = false;

	(void)kp;
	wma_awdl_bridge_get_stats(stats, sizeof(stats));
	if (hdd_awdl_mon_adapter) {
		mon_name = hdd_awdl_mon_adapter->dev->name;
		mon_vdev = hdd_awdl_mon_adapter->vdev_id;
		mon_up = test_bit(DEVICE_IFACE_OPENED,
				  &hdd_awdl_mon_adapter->event_flags);
	}
	if (hdd_awdl_ndi_adapter)
		ndi_vdev = hdd_awdl_ndi_adapter->vdev_id;

	return scnprintf(buf, 512,
			 "enabled=%u mon=%s up=%u mon_vdev=%d ndi_vdev=%d freq=%u mac=%pM %s\n",
			 READ_ONCE(hdd_awdl_enabled) ? 1 : 0,
			 mon_name, mon_up ? 1 : 0, mon_vdev, ndi_vdev,
			 READ_ONCE(hdd_awdl_freq_mhz), hdd_awdl_mac_addr, stats);
}
static const struct kernel_param_ops hdd_awdl_status_ops = {
	.get = hdd_awdl_status_get,
};
module_param_cb(awdl_status, &hdd_awdl_status_ops, NULL, 0444);
MODULE_PARM_DESC(awdl_status, "Concurrent AWDL runtime status summary");

#endif /* _WLAN_HDD_AWDL_H_ */
