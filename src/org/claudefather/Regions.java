package org.claudefather;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Anthropic 官方支持地区清单（https://www.anthropic.com/supported-countries ，
 * 2026-11-12 生效版，2026-12-13 抄录，共 185 个国家和地区）。
 * 官方规则：清单里国家的属地同样支持；不在清单里的一律不支持。
 */
final class Regions {

    private static final Set<String> SUPPORTED = new HashSet<>(Arrays.asList((
            "AL DZ AD AO AG AR AM AU AT AZ BS BH BD BB BE BZ BJ BT BO BA BW BR BN BG BF BI CV KH CM CA "
            + "CF TD CL CO KM CG CD CR CI HR CY CZ DK DJ DM DO EC EG SV GQ ER EE SZ ET FJ FI FR GA GM GE "
            + "DE GH GR GD GT GN GW GY HT HN HU IS IN ID IQ IE IL IT JM JP JO KZ KE KI KW KG LA LV LB LS "
            + "LR LY LI LT LU MG MW MY MV ML MT MH MR MU MX FM MD MC MN ME MA MZ NA NR NP NL NZ NI NE NG "
            + "MK NO OM PK PW PS PA PG PY PE PH PL PT QA RO RW KN LC VC WS SM ST SA SN RS SC SL SG SK SI "
            + "SO SB ZA KR SS ES LK SD SR SE CH TW TJ TZ TH TL TG TO TT TN TR TM TV UG UA AE GB US UY UZ "
            + "VU VA VN ZM ZW").split(" ")));

    /** 清单内国家的属地。 */
    private static final Set<String> TERRITORIES = new HashSet<>(Arrays.asList((
            "PR GU VI AS MP UM GI JE GG IM BM KY VG TC AI MS FK SH IO PN GS GP MQ RE GF YT NC PF PM WF BL MF TF "
            + "AW CW SX BQ GL FO CK NU TK NF CX CC HM AX SJ BV").split(" ")));

    private Regions() {
    }

    static boolean supported(String iso) {
        if (iso == null) {
            return false;
        }
        String c = iso.trim().toUpperCase(Locale.ROOT);
        return SUPPORTED.contains(c) || TERRITORIES.contains(c);
    }

    /** 国家码的中文名，认不出就原样返回。 */
    static String name(String iso) {
        if (iso == null || iso.trim().isEmpty()) {
            return "未知地区";
        }
        String c = iso.trim().toUpperCase(Locale.ROOT);
        if (c.length() != 2) {
            return c;
        }
        String n = new Locale("", c).getDisplayCountry(Locale.SIMPLIFIED_CHINESE);
        return n == null || n.isEmpty() || n.equals(c) ? c : n;
    }

    /** 手机网络代码（MCC）属于中国大陆、香港、澳门。 */
    static boolean chinaMcc(String operator) {
        return operator != null && (operator.startsWith("460") || operator.startsWith("454")
                || operator.startsWith("455"));
    }

    static int size() {
        return SUPPORTED.size();
    }
}
