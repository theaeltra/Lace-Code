package io.github.theaeltra.lacecode.language

private const val MAX_WORDS = 5_000
private const val MIN_LENGTH = 3
private const val TEXT_KIND = 1
private const val KEYWORD_KIND = 14

/** Languages for people. A list of words is in the way there, so it only comes when it is asked for. */
internal fun isProse(language: String) = language == "markdown" || language == "plaintext"

/** Whether names have dashes in them. */
internal fun joinsWithDash(language: String) = language == "css" || language == "scss" || language == "less"

/** The words of a language that are worth offering when no server knows better. */
internal fun keywordsOf(language: String): List<Suggestion> {
    val key = SAME[language] ?: language
    val words = KEYWORDS[key].orEmpty() + BUILT_ON[key]?.let { KEYWORDS[it] }.orEmpty()
    return words.map { Suggestion(label = it, kind = KEYWORD_KIND, order = "~1$it") }
}

/** The different words of [text]. [except] is being typed, so it only counts when it is there twice. */
internal fun wordsOf(text: String, except: String): List<Suggestion> {
    val words = LinkedHashSet<String>()
    var times = 0
    var at = 0
    while (at < text.length && words.size < MAX_WORDS) {
        if (!isPart(text[at])) {
            at++
            continue
        }
        val start = at
        while (at < text.length && isPart(text[at])) at++
        if (at - start < MIN_LENGTH || text[start].isDigit()) continue
        val word = text.substring(start, at)
        if (word == except) times++
        words += word
    }
    if (times == 1) words -= except
    return words.map { Suggestion(label = it, kind = TEXT_KIND, order = "~2$it") }
}

private fun isPart(char: Char) = char.isLetterOrDigit() || char == '_'

private val SAME = mapOf(
    "javascriptreact" to "javascript",
    "typescriptreact" to "typescript",
    "vue" to "javascript",
    "svelte" to "javascript",
    "jsonc" to "json",
    "scss" to "css",
    "less" to "css",
)

private val BUILT_ON = mapOf("typescript" to "javascript", "cpp" to "c")

private val KEYWORDS: Map<String, List<String>> = mapOf(
    "javascript" to (
        "async await break case catch class const continue debugger default delete do else export extends " +
        "false finally for from function if import in instanceof let new null of return static super " +
        "switch this throw true try typeof undefined var void while with yield console document window " +
        "Array Boolean Date Error JSON Map Math Number Object Promise RegExp Set String Symbol parseInt " +
        "parseFloat setTimeout setInterval clearTimeout clearInterval fetch require module"
        ),
    "typescript" to (
        "abstract any as asserts bigint boolean declare enum implements infer interface is keyof " +
        "namespace never number object private protected public readonly satisfies string symbol type " +
        "unknown Partial Record Readonly Pick Omit Required"
        ),
    "python" to (
        "and as assert async await break class continue def del elif else except False finally for from " +
        "global if import in is lambda match None nonlocal not or pass raise return True try while with " +
        "yield self print len range enumerate zip map filter sorted reversed open input int float str " +
        "bool list dict set tuple isinstance super property staticmethod classmethod Exception ValueError " +
        "TypeError KeyError __init__ __name__ __main__"
        ),
    "kotlin" to (
        "abstract actual annotation as break by catch class companion const constructor continue " +
        "crossinline data do else enum expect external false final finally for fun if import in infix " +
        "init inline inner interface internal is lateinit noinline null object open operator out override " +
        "package private protected public reified return sealed super suspend tailrec this throw true try " +
        "typealias val value var vararg when where while Any Boolean Double Float Int List Long Map " +
        "MutableList MutableMap Set String Unit listOf mutableListOf mapOf mutableMapOf setOf println " +
        "require check"
        ),
    "java" to (
        "abstract assert boolean break byte case catch char class continue default do double else enum " +
        "extends final finally float for if implements import instanceof int interface long native new " +
        "null package private protected public record return sealed short static super switch " +
        "synchronized this throw throws transient true false try var void volatile while yield String " +
        "Integer List Map ArrayList HashMap Object System Override Exception"
        ),
    "rust" to (
        "as async await break const continue crate dyn else enum extern false fn for if impl in let loop " +
        "match mod move mut pub ref return self Self static struct super trait true type unsafe use where " +
        "while bool char f32 f64 i8 i16 i32 i64 i128 isize str u8 u16 u32 u64 u128 usize String Vec " +
        "Option Some None Result Ok Err Box Rc Arc HashMap HashSet println! format! vec! panic! assert! " +
        "assert_eq! todo! unwrap expect clone iter collect Default Debug Clone Copy PartialEq"
        ),
    "c" to (
        "auto bool break case char const continue default do double else enum extern false float for goto " +
        "if inline int long register return short signed sizeof static struct switch true typedef union " +
        "unsigned void volatile while include define ifdef ifndef endif pragma NULL size_t uint8_t " +
        "uint16_t uint32_t uint64_t int32_t int64_t printf scanf malloc calloc realloc free strlen strcmp " +
        "strcpy memcpy memset"
        ),
    "cpp" to (
        "alignas alignof catch class concept consteval constexpr constinit const_cast co_await co_return " +
        "co_yield decltype delete dynamic_cast explicit export final friend mutable namespace new " +
        "noexcept nullptr operator override private protected public reinterpret_cast requires " +
        "static_assert static_cast template this thread_local throw try typeid typename using virtual std " +
        "string vector map unordered_map unique_ptr shared_ptr make_unique make_shared cout cin endl"
        ),
    "csharp" to (
        "abstract as async await base bool break byte case catch char checked class const continue " +
        "decimal default delegate do double else enum event explicit extern false finally fixed float for " +
        "foreach get if implicit in init int interface internal is lock long namespace new null object " +
        "operator out override params private protected public readonly record ref required return sbyte " +
        "sealed set short sizeof static string struct switch this throw true try typeof uint ulong using " +
        "var virtual void volatile when where while yield Console Task List Dictionary"
        ),
    "go" to (
        "any bool break byte case chan complex128 const continue default defer else error fallthrough " +
        "false float32 float64 for func go goto if import int int8 int16 int32 int64 interface iota map " +
        "nil package range return rune select string struct switch true type uint uint8 uint16 uint32 " +
        "uint64 var append cap close copy delete len make new panic print println recover fmt Println " +
        "Printf Sprintf Errorf"
        ),
    "php" to (
        "abstract and array as break callable case catch class clone const continue declare default do " +
        "echo else elseif empty enum extends false final finally fn for foreach function global if " +
        "implements include include_once instanceof insteadof interface isset list match namespace new " +
        "null or parent print private protected public readonly require require_once return self static " +
        "string switch this throw trait true try unset use var void while xor yield"
        ),
    "shellscript" to (
        "alias break case cd continue declare do done echo elif else esac eval exec exit export false fi " +
        "for function getopts grep if in local mkdir printf pwd read readonly return select set shift " +
        "source test then time trap true type unset until wait while awk sed cat chmod cp curl find head " +
        "mv rm sort tail tar touch wc xargs"
        ),
    "ruby" to (
        "alias and begin break case class def defined? do else elsif end ensure extend false for if in " +
        "include lambda loop module next nil not or private proc protected public puts raise redo require " +
        "require_relative rescue retry return self super then true undef unless until when while yield " +
        "attr_accessor attr_reader attr_writer each initialize"
        ),
    "swift" to (
        "actor any as associatedtype async await break case catch class continue convenience default " +
        "defer deinit didSet do else enum extension fallthrough false fileprivate final for func get " +
        "guard if import in init inout internal is lazy let mutating nil open operator override private " +
        "protocol public repeat required rethrows return self Self set some static struct subscript super " +
        "switch throw throws true try typealias unowned var weak where while Array Bool Dictionary Double " +
        "Int Optional String print"
        ),
    "dart" to (
        "abstract as assert async await base break case catch class const continue covariant default " +
        "deferred do double dynamic else enum export extends extension external factory false final " +
        "finally for Function get hide if implements import in int interface is late library List Map " +
        "mixin new null num on operator part print required rethrow return sealed set Set show static " +
        "String super switch sync this throw true try typedef var void when while with yield Widget " +
        "BuildContext build setState Future Stream"
        ),
    "lua" to (
        "and break do else elseif end false for function goto if in local nil not or repeat return then " +
        "true until while print pairs ipairs require tostring tonumber type table string math io os " +
        "setmetatable getmetatable pcall error"
        ),
    "sql" to (
        "ADD ALTER AND AS ASC BETWEEN BIGINT BOOLEAN BY CASE CHECK COLUMN COMMIT CONSTRAINT COUNT CREATE " +
        "DATE DEFAULT DELETE DESC DISTINCT DROP ELSE END EXISTS FOREIGN FROM FULL GROUP HAVING IN INDEX " +
        "INNER INSERT INT INTEGER INTO IS JOIN KEY LEFT LIKE LIMIT NOT NULL OFFSET ON OR ORDER OUTER " +
        "PRIMARY REFERENCES RIGHT ROLLBACK SELECT SET SUM TABLE TEXT THEN TIMESTAMP TRANSACTION UNION " +
        "UNIQUE UPDATE VALUES VARCHAR VIEW WHEN WHERE WITH"
        ),
    "groovy" to (
        "abstract as assert boolean break case catch class continue def default do double else enum " +
        "extends false final finally float for if implements import in instanceof int interface long new " +
        "null package private protected public return static super switch this throw throws trait true " +
        "try void while println"
        ),
    "json" to (
        "true false null"
        ),
    "yaml" to (
        "true false null"
        ),
    "toml" to (
        "true false"
        ),
    "css" to (
        "absolute auto block bold border-box center column cover currentColor dashed ease ease-in " +
        "ease-in-out ease-out fixed flex flex-end flex-start grid hidden important infinite inherit " +
        "initial inline inline-block inline-flex linear none normal nowrap pointer relative repeat revert " +
        "row solid space-around space-between space-evenly sticky stretch transparent underline unset " +
        "uppercase visible wrap hover focus active before after first-child last-child nth-child not root " +
        "var calc rgb rgba linear-gradient minmax clamp"
        ),
).mapValues { it.value.split(' ') }
