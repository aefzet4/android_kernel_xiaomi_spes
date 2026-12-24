/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * Cross-TU prototypes for OnePlus 7 Pro (guacamole / WCN3998, qcacld-3.0
 * 4.14 LL datapath) concurrent AWDL support.
 */
#ifndef _WLAN_AWDL_API_H_
#define _WLAN_AWDL_API_H_

#include <linux/types.h>
#include <linux/netdevice.h>

struct wlan_objmgr_psoc;
struct wlan_objmgr_vdev;
struct hdd_context;
struct hdd_adapter;
struct sk_buff;

/* WMA TX bridge + WMI RX MAC filter (core/wma/src/wma_awdl_bridge.h) */
int wma_awdl_bridge_start(struct wlan_objmgr_vdev *ndi_vdev,
			  struct net_device *mon_dev, uint16_t freq);
int wma_awdl_bridge_set_freq(uint16_t freq);
int wma_awdl_bridge_stop(void);
netdev_tx_t wma_awdl_bridge_xmit(struct sk_buff *skb, struct net_device *dev);
int wma_awdl_rx_filter_arm(uint8_t vdev_id, const uint8_t *mac, uint16_t freq);
int wma_awdl_rx_filter_clear(uint8_t vdev_id);
bool awdl_rx_filter_reply(struct wlan_objmgr_psoc *psoc,
			  uint32_t vdev_id, uint32_t status);
void wma_awdl_bridge_get_stats(char *buf, size_t len);

/*
 * genoa LL monitor RX synthesis: sniffed mgmt frames arrive as
 * WMI_MGMT_RX_EVENTID (wma_mgmt.c wma_mgmt_rx_process) because the HTT
 * rx ring never delivers in STA con_mode; this forwards a
 * radiotap-wrapped copy to the AWDL monitor netdev.
 */
void wma_awdl_mon_rx_fwd(uint32_t chan_freq, int32_t rssi, uint32_t snr,
			 const uint8_t *frame, uint32_t len);
uint32_t wma_awdl_mon_rx_fwd_count(void);

/* Account one forwarded RX frame on the monitor adapter's stats
 * (hdd_get_stats reports adapter->stats, not dev->stats). */
void hdd_awdl_mon_rx_account(uint32_t len);

/*
 * HDD concurrent AWDL + LL DP monitor coexist state
 * (core/hdd/src/wlan_hdd_awdl.h, defined in wlan_hdd_main.c TU).
 *
 * hdd_awdl_mon_coexist_owned() is the lifecycle claim (awdl_enable=1
 * owns the monitor adapter: __hdd_mon_open vdev start, monitor channel).
 * hdd_awdl_mon_vdevless() is the v7 default (awdl_mon_vdev=0): awdlmon0
 * carries no FW monitor vdev/session - RX via the WMI mgmt-rx fwd hook
 * (p2p MAC RX filter on the NDI vdev), TX via the mgmt-TX bridge.
 * hdd_awdl_mon_ring_dispatch() is the HTT LL rx ring monitor dispatch
 * state (awdl enabled AND ring flags armed at load) used by ol_rx.c;
 * htt_h2t.c uses hdd_awdl_mon_ring_armed() at attach.
 */
bool hdd_awdl_mon_coexist_owned(void);
bool hdd_awdl_mon_vdevless(void);
bool hdd_awdl_mon_ring_dispatch(void);
bool hdd_awdl_mon_regular_rx(void);
bool hdd_awdl_mon_mo_data_rx(void);
uint32_t hdd_awdl_get_ndi_freq(void);

/*
 * vdev id of the active AWDL monitor vdev, or WLAN_UMAC_VDEV_ID_MAX
 * when inactive. Used by ol_rx.c to dispatch RX in-order indications
 * to the monitor pop function (radiotap/raw) instead of the normal
 * decap path.
 */
uint8_t hdd_awdl_mon_vdev_id(void);

/*
 * Load-time arm state of the HTT rx ring monitor delivery flags
 * (read by core/dp/htt/htt_h2t.c when the single RX_RING_CFG message
 * is built at HTT attach; implemented in core/hdd/src/wlan_hdd_awdl.h).
 */
bool hdd_awdl_mon_ring_armed(void);

/* NDI lifecycle helpers (core/hdd/src/wlan_hdd_nan_datapath.c) */
int hdd_awdl_ndi_create(struct hdd_context *hdd_ctx, const char *iface_name,
			const uint8_t *mac_addr, uint32_t freq,
			struct hdd_adapter **out_adapter);
int hdd_awdl_ndi_destroy(struct hdd_context *hdd_ctx,
			 struct hdd_adapter *adapter);

#endif /* _WLAN_AWDL_API_H_ */
