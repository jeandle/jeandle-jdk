/*
 * Copyright (c) 2025, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 */

#ifndef SHARE_JEANDLE_JEANDLESTRINGSEARCH_HPP
#define SHARE_JEANDLE_JEANDLESTRINGSEARCH_HPP

#include <stdint.h>

// Constant-space Two-Way search (Crochemore and Perrin). The compiled caller
// owns this state across polls. Only character indices and counts survive a
// step, so both arrays may move before the next call.
class JeandleStringSearch {
  enum Phase { forward_suffix, reverse_suffix, check_period, right_half, left_half };
  Phase _phase = forward_suffix;
  int _pos;
  int _suffix = -1;
  int _candidate = 0;
  int _offset = 1;
  int _period = 1;
  int _split = 0;
  int _forward_period = 0;
  int _remembered = 0;
  int _memory = 0;

  template <typename T>
  bool maximal_suffix(const T* target, int count, int& budget) {
    while (_offset < count - _candidate) {
      if (budget == 0) return false;
      budget--;
      uint16_t a = target[_candidate + _offset];
      uint16_t b = target[_suffix + _offset];
      if (a == b) {
        if (_offset == _period) {
          _candidate += _period;
          _offset = 1;
        } else {
          _offset++;
        }
      } else if (_phase == reverse_suffix ? a > b : a < b) {
        _candidate += _offset;
        _offset = 1;
        _period = _candidate - _suffix;
      } else {
        _suffix = _candidate;
        _candidate++;
        _offset = _period = 1;
      }
    }
    return true;
  }

  template <typename T>
  bool prepare(const T* target, int count, int& budget) {
    if (_phase == forward_suffix) {
      if (!maximal_suffix(target, count, budget)) return false;
      _split = _suffix + 1;
      _forward_period = _period;
      _suffix = -1;
      _candidate = 0;
      _offset = _period = 1;
      _phase = reverse_suffix;
    }
    if (_phase == reverse_suffix) {
      if (!maximal_suffix(target, count, budget)) return false;
      if (_suffix + 1 > _split) {
        _split = _suffix + 1;
      } else {
        _period = _forward_period;
      }
      _offset = 0;
      _phase = check_period;
    }
    while (_offset < _split) {
      if (budget == 0) return false;
      budget--;
      if (uint16_t(target[_offset]) != uint16_t(target[_offset + _period])) break;
      _offset++;
    }
    if (_offset == _split) {
      _remembered = count - _period;
    } else {
      int right = count - _split;
      _period = (_split - 1 > right ? _split - 1 : right) + 1;
    }
    _offset = _split;
    _phase = right_half;
    return true;
  }

 public:
  // Distinct from all valid indices and Java's -1 for a completed miss.
  static constexpr int more = -2;

  explicit JeandleStringSearch(int from) : _pos(from) {}

  // All counts and the starting index are validated nonnegative Java
  // character indices. The target is nonempty and the budget is positive.
  template <typename S, typename T>
  int advance(const S* source, int source_count, const T* target, int target_count, int budget) {
    int limit = source_count - target_count;
    if (_pos > limit) return -1;
    if (_phase <= check_period && !prepare(target, target_count, budget)) return more;

    // The last full period contains every character's rightmost occurrence.
    // Without a proven period, _remembered is zero and we need the whole
    // needle. If only part fits, an absent byte rules out just that suffix.
    // Charge at most a quarter of the remaining budget to rebuilding the
    // leaf-local table, leaving the rest for linear search progress.
    int shifts[256];
    int period = target_count - _remembered;
    int window = period < budget / 4 ? period : budget / 4;
    if (window > 0) {
      budget -= window;
      int absent = window == period ? target_count : window;
      for (int i = 0; i < 256; i++) shifts[i] = absent;
      for (int i = target_count - window; i < target_count; i++) {
        shifts[uint16_t(target[i]) & 255] = target_count - 1 - i;
      }
    }

    while (_pos <= limit) {
      if (_phase == right_half) {
        if (window > 0 && _offset == _split) {
          if (budget == 0) return more;
          budget--;
          int skip = shifts[uint16_t(source[_pos + target_count - 1]) & 255];
          if (skip != 0) {
            _pos += skip > _memory ? skip : _memory;
            _memory = 0;
            continue;
          }
        }
        if (_offset < _memory) _offset = _memory;
        while (_offset < target_count) {
          if (budget == 0) return more;
          budget--;
          if (uint16_t(target[_offset]) != uint16_t(source[_pos + _offset])) break;
          _offset++;
        }
        if (_offset < target_count) {
          _pos += _offset - _split + 1;
          _offset = _split;
          _memory = 0;
          continue;
        }
        _offset = _split;
        _phase = left_half;
      }
      while (_offset > _memory) {
        if (budget == 0) return more;
        budget--;
        if (uint16_t(target[_offset - 1]) != uint16_t(source[_pos + _offset - 1])) break;
        _offset--;
      }
      if (_offset <= _memory) return _pos;
      _pos += _period;
      _memory = _remembered;
      _offset = _split;
      _phase = right_half;
    }
    return -1;
  }
};

#endif // SHARE_JEANDLE_JEANDLESTRINGSEARCH_HPP
