; The grammar crate has no highlight query, so this one is ours.

(identifier) @variable

(user_type (identifier) @type)
(class_declaration name: (identifier) @type)
(object_declaration name: (identifier) @type)
(type_alias type: (identifier) @type)
(type_parameter (identifier) @type)
(enum_entry (identifier) @constant)
(companion_object name: (identifier) @type)

(function_declaration name: (identifier) @function)
(call_expression . (identifier) @function)
(call_expression . (navigation_expression (identifier) @function .))
(infix_expression (_) . (identifier) @function)
(callable_reference (identifier) @function .)

((identifier) @constant
  (#match? @constant "^[A-Z][A-Z0-9_]+$"))

(annotation) @attribute
(file_annotation) @attribute
(label) @label

(string_literal) @string
(multiline_string_literal) @string
(character_literal) @string
(escape_sequence) @escape
(interpolation) @embedded
(number_literal) @number
(float_literal) @number

(line_comment) @comment
(block_comment) @comment
(shebang) @comment

[
  "abstract" "actual" "annotation" "as" "as?" "by" "catch" "class" "companion"
  "const" "constructor" "crossinline" "data" "delegate" "do" "dynamic" "else"
  "enum" "expect" "external" "field" "file" "final" "finally" "for" "fun" "get"
  "if" "import" "in" "!in" "infix" "init" "inline" "inner" "interface"
  "internal" "is" "!is" "lateinit" "noinline" "object" "open" "operator" "out"
  "override" "package" "param" "private" "property" "protected" "public"
  "receiver" "return" "return@" "sealed" "set" "setparam" "super" "super@"
  "suspend" "tailrec" "this" "this@" "throw" "try" "typealias" "val" "value"
  "var" "vararg" "when" "where" "while"
] @keyword
(reification_modifier) @keyword

[ "$" "${" ] @punctuation.special
[
  "!" "!!" "!=" "!==" "%" "%=" "&&" "*" "*=" "+" "++" "+=" "-" "--" "-=" "->"
  ".." "..<" "/" "/=" "::" "<=" "=" "==" "===" ">=" "?" "?." "?:" "||"
] @operator
