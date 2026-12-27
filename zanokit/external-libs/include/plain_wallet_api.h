// Copyright (c) 2014-2025 Zano Project
// Distributed under the MIT/X11 software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.
#pragma once

#include <string>
#include <cstdint>
//#include "../common/error_codes.h"

namespace plain_wallet
{
  typedef int64_t hwallet;
  std::string init(const std::string& address, const std::string& working_dir, int log_level);
  std::string init(const std::string& ip, const std::string& port, const std::string& working_dir, int log_level);
  void deinit();
  std::string reset();
  std::string set_log_level(int log_level);
  std::string get_version();
  std::string get_wallet_files();
  std::string get_export_private_info(const std::string& target_dir);
  std::string delete_wallet(const std::string& file_name);
  std::string get_address_info(const std::string& addr);

  std::string get_appconfig(const std::string& encryption_key);
  std::string set_appconfig(const std::string& conf_str, const std::string& encryption_key);
  std::string generate_random_key(uint64_t lenght);
  std::string get_logs_buffer();
  std::string truncate_log();
  std::string get_connectivity_status();
  // Routes every daemon connection through a SOCKS5 proxy, resolving hosts at the proxy; an
  // empty host connects directly again. Applies to connections opened from then on.
  void set_socks_proxy(const std::string& host, uint16_t port);

  std::string open(const std::string& path, const std::string& password);
  std::string restore(const std::string& seed, const std::string& path, const std::string& password, const std::string& seed_password);
  std::string generate(const std::string& path, const std::string& password);
  std::string get_opened_wallets();  


  std::string get_wallet_status(hwallet h);
  std::string close_wallet(hwallet h);
  std::string invoke(hwallet h, const std::string& params);
  
  //async api
  std::string async_call(const std::string& method_name, uint64_t instance_id, const std::string& params);
  std::string try_pull_result(uint64_t);
  std::string sync_call(const std::string& method_name, uint64_t instance_id, const std::string& params);

  //cake wallet api extension
  bool is_wallet_exist(const std::string& path);
  std::string get_wallet_info(hwallet h);
  std::string reset_wallet_password(hwallet h, const std::string& password);
  uint64_t get_current_tx_fee(uint64_t priority); // 0 (default), 1 (unimportant), 2 (normal), 3 (elevated), 4 (priority)
  uint64_t get_timestamp_from_word(const std::string& word, bool& password_used);
  std::string generate_address_from_derivation(const std::string& secret_derivation_hex, bool is_auditable);
  std::string generate_address(const std::string& seed, const std::string& seed_password);

  // For a wallet that is kept watch-only, with its spend key brought only for the length of a
  // call. None of the three opens a wallet in the wallets manager or writes the spend key to a
  // file. On failure each returns "ERROR:" followed by the reason.

  // The tracking seed (address:view secret key[:creation timestamp]) of the wallet the secret
  // derivation gives: what restore() makes a watch-only wallet from.
  std::string get_tracking_seed_from_derivation(const std::string& secret_derivation_hex, bool is_auditable, uint64_t creation_timestamp);
  // Signs a transfer a watch-only wallet built (the tx_unsigned_hex of its transfer call).
  // Returns the tx_signed_hex for that wallet's submit_transfer.
  std::string sign_transfer(const std::string& secret_derivation_hex, bool is_auditable, const std::string& tx_unsigned_hex);
  // Gives a watch-only wallet file the key images of the outputs it has seen, so that it can
  // tell which of them are spent. The file must not be open; it is written back with its
  // history cleared, and syncs again from its start when next opened.
  std::string restore_key_images(const std::string& secret_derivation_hex, bool is_auditable, const std::string& watch_only_wallet_path, const std::string& password);

  //callback-mode for async calls
  typedef void (*callback_type)(uint64_t job_id, const std::string& job_response);
  void set_callback(callback_type callback);
}


