package com.lab.ringcollect.core.model

/** Native integer fields extracted from packed C typedefs at c5826745.
 * Values preserve sentinels, reserved bytes and source scaling; they are not validated health results.
 */
object ApolloR18FeatureFields {
    data class Field(val name: String, val kind: String, val offset: Int, val bytes: Int)
    private val declarations = mapOf(
        1 to "peak_sample_index:u32 ibi_ms:u16 amp:u16 validity:u8 quality:u8",
        2 to "timestamp:u32 hr:u8",
        3 to "timestamp:u32 rmssd_ms:u16",
        4 to "timestamp:u32 spo2:u8",
        5 to "timestamp:u32 mad_mean:u16 mad_max:u16 mad_iqr:u16",
        6 to "timestamp:u32 acc_std:u16 enmo_mg:u16 acc_jerk:u16 acc_peak_count:u16 hr_mean:u8 hr_quality:u8",
        7 to "timestamp:u32 danglez_mean:i16 danglez_max:i16 danglez_iqr:i16",
        8 to "timestamp:u32 stride_frequency:u16 stride_amplitude_frac:u16 gait_amplitude_frac:u16 frequency_bin_high_frac:u16 frequency_bin_mid_frac:u16 first_non_locomotor_amp_frac:u16 first_non_locomotor_freq:u16 total_amplitude_mg:u16 sum_accel_mg_std:u16 y_accel_std_ratio:u16 z_accel_std_ratio:u16",
        9 to "timestamp:u32 sec_sedentary:u16 sec_light:u16 sec_moderate:u16 sec_vigorous:u16",
        10 to "timestamp:u32 step:u32 distance:u32 calorie:u32",
        11 to "timestamp:u32 kcal_30s_milli:u16 intensity_band:u8 hr_quality:u8",
        12 to "timestamp:u32 skin_temp:i16",
        13 to "timestamp:u32 hf_temp:i16",
        14 to "timestamp:u32 wear_status:u8",
        15 to "timestamp:u32 bedtime_start:u32 bedtime_end:u32",
        16 to "timestamp:u32 hr:u8 quality:u8",
        17 to "timestamp:u32 afe_type:u8 row_count:u8 rows[0].pair_id:u8 rows[0].led_current_level:u8 rows[0].led_pulse_width_level:u8 rows[0].adc_integration_level:u8 rows[0].pd_gain_level:u8 rows[1].pair_id:u8 rows[1].led_current_level:u8 rows[1].led_pulse_width_level:u8 rows[1].adc_integration_level:u8 rows[1].pd_gain_level:u8 rows[2].pair_id:u8 rows[2].led_current_level:u8 rows[2].led_pulse_width_level:u8 rows[2].adc_integration_level:u8 rows[2].pd_gain_level:u8 rows[3].pair_id:u8 rows[3].led_current_level:u8 rows[3].led_pulse_width_level:u8 rows[3].adc_integration_level:u8 rows[3].pd_gain_level:u8",
        18 to "timestamp:u32 pr:u8 tier:u8 conf:u8 noise:u8 sqi:u16 wear:u8 meas_state:u8",
        19 to "timestamp:u32 phase:u8 calib_status:u8 row_count:u8 rows[0].pair_id:u8 rows[0].cur_level:u8 rows[0].int_level:u8 rows[0].gain_level:u8 rows[0].hw_ma_x4:u8 rows[0].hw_tint:u8 rows[0].hw_adc_rge:u8 rows[0].rc:i8 rows[1].pair_id:u8 rows[1].cur_level:u8 rows[1].int_level:u8 rows[1].gain_level:u8 rows[1].hw_ma_x4:u8 rows[1].hw_tint:u8 rows[1].hw_adc_rge:u8 rows[1].rc:i8 rows[2].pair_id:u8 rows[2].cur_level:u8 rows[2].int_level:u8 rows[2].gain_level:u8 rows[2].hw_ma_x4:u8 rows[2].hw_tint:u8 rows[2].hw_adc_rge:u8 rows[2].rc:i8 rows[3].pair_id:u8 rows[3].cur_level:u8 rows[3].int_level:u8 rows[3].gain_level:u8 rows[3].hw_ma_x4:u8 rows[3].hw_tint:u8 rows[3].hw_adc_rge:u8 rows[3].rc:i8 calib_motion:u8",
        20 to "timestamp:u32 evt:u8 mode:u8 src:u8 end_reason:u8 elapsed_s:u16 raw_drop_total:u32",
        21 to "timestamp:u32 rmssd:u16 sdnn:u16 nn50:u16 pnn50:u8 mean_rr_ms:u16 lf_power:u32 hf_power:u32 lf_hf_ratio_x100:u16 tp_power:u32 lf_nu:u8 hf_nu:u8",
        22 to "timestamp:u32 intensity_mg:u16 short_act:u16 long_act:u16",
        23 to "t0_s:u32 t1_s:u32 freq0_bpm[0]:u16 freq0_bpm[1]:u16 freq0_bpm[2]:u16 freq0_bpm[3]:u16 freq0_bpm[4]:u16 freq1_bpm[0]:u16 freq1_bpm[1]:u16 freq1_bpm[2]:u16 freq1_bpm[3]:u16 freq1_bpm[4]:u16 power[0]:u8 power[1]:u8 power[2]:u8 power[3]:u8 power[4]:u8 count:u8",
        24 to "t0_s:u32 t1_s:u32 freq0_bpm[0]:u16 freq0_bpm[1]:u16 freq0_bpm[2]:u16 freq0_bpm[3]:u16 freq0_bpm[4]:u16 freq1_bpm[0]:u16 freq1_bpm[1]:u16 freq1_bpm[2]:u16 freq1_bpm[3]:u16 freq1_bpm[4]:u16 power[0]:u8 power[1]:u8 power[2]:u8 power[3]:u8 power[4]:u8 count:u8",
        25 to "timestamp:u32 slot:u8 reserved:u8 axis_std_sum_mg:u16 axis_y_ratio_x10000:u16 axis_z_ratio_x10000:u16 power_stride_freq_mhz:u16 power_stride_ratio_x10000:u16 power_harm_ratio_x10000:u16 power_nonstep_freq_mhz:u16 power_nonstep_ratio_x10000:u16 power_mid_ratio_x10000:u16 power_high_ratio_x10000:u16 power_total_amp_mg:u16 half_stride_freq_mhz:u16 half_stride_ratio_x10000:u16 half_sub_ratio_x10000:u16 half_nonstep_freq_mhz:u16 half_nonstep_ratio_x10000:u16 half_mid_ratio_x10000:u16 half_high_ratio_x10000:u16 half_total_amp_mg:u16",
        26 to "timestamp:u32 facing_code:u8 move_sec:u8 regular_flag:u8 low_count:u8 high_count:u8 reserved:u8 mean_x_mg:i16 mean_y_mg:i16 mean_z_mg:i16",
        27 to "timestamp:u32 spo2:u8 reserved:u8 spo2_sqi:u16",
        28 to "timestamp:u32 met_x10:u8",
        29 to "t0_s:u32 i2[0]:u16 i2[1]:u16 i2[2]:u16 i2[3]:u16 i2[4]:u16 i2[5]:u16",
        30 to "ts:u32 prev:u8 next:u8 cause:u8 wear:u8 charge:u8 tz_q15:i8 bat_pct:u8 cfg_ver:u8",
        31 to "ts:u32 cap:u8 evt:u8 reason:u8 flags:u8 seq:u16 elapsed_s:u16 param:u16",
        32 to "unix_s:u32 ms:u16 ibi_ms:u16 amp:u16 flags:u8 quality:u8",
        33 to "start_unix_s:u32 duration_s:u16 n_beats:u16 n_diff:u16 rmssd_ms:u16 hr_avg:u8 hr_min:u8 hr_max:u8 coverage_pct:u8 accuracy:u8 source:u8 flags:u8 reserved:u8",
        34 to "timestamp:u32 spo2:u8 flags:u8 r_x1000:u16 pi_ir_x10000:u16 pi_red_x10000:u16 spo2_sqi:u16",
        35 to "timestamp:u32 skin_centi:i16 hf_uv_x10:i16 hf_ts_centi:i16 core_centi:i16 hr_used:u8 valid_s:u8 flags:u8 hr_age_10s:u8",
        36 to "timestamp:u32 steps:u16 active_s:u8 flags:u8",
        37 to "timestamp:u32 mad_iqr:u16 mad_max:u16 mad_mean:u16 dangle_iqr:u16 dangle_max:u16 dangle_mean:u16 n_samples:u16",
        38 to "timestamp:u32 state:u8 intensity:u8 cadence_spm:u8 conf:u8",
        39 to "timestamp:u32 fs_hz:u8 avg_n:u8 channel:u8 quality:u8 n_points:u16 flags:u8 reserved:u8",
        40 to "timestamp:u32 algo_ver[0]:u8 algo_ver[1]:u8 algo_ver[2]:u8 algo_ver[3]:u8 algo_ver[4]:u8 algo_ver[5]:u8 algo_ver[6]:u8 algo_ver[7]:u8 proto_ver:u8 reason:u8 type_table_crc:u32 met_map_ver:u8 ridge_cal_ver:u8 acm_spec_ver:u8 motion_sem_ver:u8 hr5_spec_ver:u8 reserved:u8",
    )
    fun schema(type: Int): List<Field> {
        var offset = 0
        return declarations[type]?.split(' ')?.map { token ->
            val (name, kind) = token.split(':')
            val bytes = when(kind) { "u8", "i8" -> 1; "u16", "i16" -> 2; else -> 4 }
            Field(name,kind,offset,bytes).also { offset += bytes }
        } ?: emptyList()
    }
    fun decode(type: Int, record: ByteArray): Map<String, Long>? {
        val fields = schema(type)
        if (fields.isEmpty() || record.size != fields.last().let { it.offset+it.bytes }) return null
        return fields.associate { f ->
            val value: Long = when(f.kind) {
                "u8" -> ApolloR18Protocol.u8(record,f.offset).toLong()
                "i8" -> record[f.offset].toLong()
                "u16" -> ApolloR18Protocol.u16(record,f.offset).toLong()
                "i16" -> ApolloR18Protocol.i16(record,f.offset).toLong()
                "u32" -> ApolloR18Protocol.u32(record,f.offset)
                else -> ApolloR18Protocol.i32(record,f.offset).toLong()
            }
            f.name to value
        }
    }
}
