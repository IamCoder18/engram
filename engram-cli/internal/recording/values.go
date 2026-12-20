package recording

import (
	"encoding/base64"
	"fmt"
	"strconv"

	"github.com/IamCoder18/engram/engram-cli/internal/engramproto"
	"github.com/IamCoder18/engram/engram-cli/internal/javfmt"
)

// Decode converts a TopicValue into a plain Go value: float64, float32,
// int32, int64, bool, string, []byte, or the Unrecorded sentinel. It never
// returns nil, mirroring Values.decode in Java.
func Decode(v *engramproto.TopicValue) any {
	if v == nil {
		return UnrecordedValue
	}
	switch x := v.GetVal().(type) {
	case *engramproto.TopicValue_DoubleVal:
		return x.DoubleVal
	case *engramproto.TopicValue_FloatVal:
		return x.FloatVal
	case *engramproto.TopicValue_Int32Val:
		return x.Int32Val
	case *engramproto.TopicValue_Int64Val:
		return x.Int64Val
	case *engramproto.TopicValue_BoolVal:
		return x.BoolVal
	case *engramproto.TopicValue_StringVal:
		return x.StringVal
	case *engramproto.TopicValue_BytesVal:
		return x.BytesVal
	default:
		return UnrecordedValue
	}
}

// ToText renders a decoded value for text output, as Values.toText does:
// bytes become "base64:...", the unrecorded sentinel "<unrecorded>", and
// numbers render the way Java's String.valueOf renders them.
func ToText(v any) string {
	if v == nil {
		return ""
	}
	switch t := v.(type) {
	case []byte:
		return "base64:" + base64.StdEncoding.EncodeToString(t)
	case float64:
		return javfmt.DoubleToString(t)
	case float32:
		return javfmt.FloatToString(t)
	case int32:
		return strconv.FormatInt(int64(t), 10)
	case int64:
		return strconv.FormatInt(t, 10)
	case bool:
		return strconv.FormatBool(t)
	case string:
		return t
	case Unrecorded:
		return "<unrecorded>"
	default:
		return fmt.Sprint(t)
	}
}
