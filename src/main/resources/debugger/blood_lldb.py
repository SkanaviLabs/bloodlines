# Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
# SPDX-License-Identifier: Apache-2.0
"""Shows the text of Blood's `str` and the elements of `Vec<T>` in LLDB.

The debug information of Blood describes `str` only by its size, and the elements of a `Vec` only by the name of
its type, such as `Vec_i32`. The layouts below were read from programs built with Blood 0.0.23 and 0.0.28 to 0.0.30. A value
that does not fit them is left as LLDB shows it: Blood frees a value after its last use, so memory may hold anything.
"""

import lldb
import struct

STR_SIZE = 24
VEC_SIZE = 24
INLINE_TAG = 0x80
INLINE_MAX = 23
MAX_TEXT = 1024
MAX_LENGTH = 1 << 40

BASIC_TYPES = {
    "bool": lldb.eBasicTypeBool,
    "i8": lldb.eBasicTypeSignedChar,
    "u8": lldb.eBasicTypeUnsignedChar,
    "i16": lldb.eBasicTypeShort,
    "u16": lldb.eBasicTypeUnsignedShort,
    "i32": lldb.eBasicTypeInt,
    "u32": lldb.eBasicTypeUnsignedInt,
    "i64": lldb.eBasicTypeLongLong,
    "u64": lldb.eBasicTypeUnsignedLongLong,
    "f32": lldb.eBasicTypeFloat,
    "f64": lldb.eBasicTypeDouble,
}


def read(process, address, size):
    if size == 0:
        return b""
    error = lldb.SBError()
    data = process.ReadMemory(address, size, error)
    return data if error.Success() and data is not None and len(data) == size else None


def quote(data, truncated):
    if truncated:
        # The cut may be inside a character.
        text = data.decode("utf-8", "ignore")
    else:
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            return None
    text = text.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    text = "".join(c if c.isprintable() else "\\u{%x}" % ord(c) for c in text)
    return '"%s"%s' % (text, "..." if truncated else "")


def text_of(raw, read_memory):
    """The quoted text of the 24 bytes of a `str`, or None. The last byte of an inline text is 0x80 + its length."""
    tag = raw[STR_SIZE - 1]
    if tag >= INLINE_TAG:
        length = tag - INLINE_TAG
        return quote(raw[:length], False) if length <= INLINE_MAX else None
    pointer, length, capacity = struct.unpack("<QQQ", raw)
    # A capacity of 0 marks static text.
    if length > MAX_LENGTH or capacity > MAX_LENGTH or (capacity != 0 and length > capacity):
        return None
    if length == 0:
        return '""'
    shown = min(length, MAX_TEXT)
    data = read_memory(pointer, shown) if pointer != 0 else None
    return quote(data, shown < length) if data is not None else None


def str_summary(value, _internal):
    value = value.GetNonSyntheticValue()
    address = value.GetLoadAddress()
    if value.GetByteSize() != STR_SIZE or address == lldb.LLDB_INVALID_ADDRESS:
        return ""
    process = value.GetProcess()
    raw = read(process, address, STR_SIZE)
    return (text_of(raw, lambda at, size: read(process, at, size)) or "") if raw is not None else ""


class NoChildren:
    """A `str` has nothing to expand."""

    def __init__(self, _value, _internal):
        pass

    def num_children(self, _max_count=None):
        return 0

    def has_children(self):
        return False

    def get_child_index(self, _name):
        return -1

    def get_child_at_index(self, _index):
        return None

    def update(self):
        return False


def element_type(target, sibling, name):
    """The type that `Vec_<name>` holds. Type names have no namespace, so two different types may share one.

    `sibling` is any type of the program. The target itself may answer with a type of Swift, which has no size.
    """
    if name in BASIC_TYPES:
        type = sibling.GetBasicType(BASIC_TYPES[name])
        return type if type.GetByteSize() > 0 else None
    if name == "Str":
        # `Vec<str>`, or a `Vec` of a type of the program that is called `Str`.
        if target.FindTypes("Str").GetSize() > 0:
            return None
        name = "str"
    found = target.FindTypes(name)
    types = [found.GetTypeAtIndex(i) for i in range(found.GetSize())]
    types = [t for t in types if t.GetByteSize() > 0]
    if not types or len({shape(t) for t in types}) != 1:
        return None
    return types[0]


def shape(type):
    fields = [type.GetFieldAtIndex(i) for i in range(type.GetNumberOfFields())]
    return type.GetByteSize(), tuple((f.GetName(), f.GetOffsetInBytes(), f.GetType().GetName()) for f in fields)


class VecChildren:
    def __init__(self, value, _internal):
        self.value = value
        self.update()

    def update(self):
        self.pointer = self.length = 0
        self.type = None
        items = self.value.GetChildMemberWithName("items")
        if self.value.GetByteSize() != VEC_SIZE or not items.IsValid():
            return False
        pointer, length, capacity = (
            items.GetChildMemberWithName(name).GetValueAsUnsigned(0) for name in ("ptr", "len", "cap")
        )
        if pointer == 0 or length > MAX_LENGTH or (capacity != 0 and length > capacity):
            return False
        type = element_type(self.value.GetTarget(), items.GetType(), self.value.GetTypeName()[len("Vec_"):])
        if type is not None and type.IsValid():
            self.pointer, self.length, self.type = pointer, length, type
        return False

    def fits(self):
        return self.type is not None

    def num_children(self, max_count=None):
        if not self.fits():
            return self.value.GetNumChildren()
        return self.length if max_count is None else min(self.length, max_count)

    def has_children(self):
        return True

    def get_child_index(self, name):
        if not self.fits():
            return self.value.GetIndexOfChildWithName(name)
        try:
            return int(name.strip("[]"))
        except ValueError:
            return -1

    def get_child_at_index(self, index):
        if not self.fits():
            return self.value.GetChildAtIndex(index)
        if not 0 <= index < self.length:
            return None
        address = self.pointer + index * self.type.GetByteSize()
        return self.value.CreateValueFromAddress("[%d]" % index, address, self.type)


def vec_summary(value, _internal):
    length = value.GetNonSyntheticValue().GetChildMemberWithName("items").GetChildMemberWithName("len")
    count = length.GetValueAsUnsigned(MAX_LENGTH + 1)
    return "len = %d" % count if count <= MAX_LENGTH else ""


def __lldb_init_module(debugger, _internal):
    module = __name__
    for command in (
        "type summary add -w blood -F %s.str_summary str" % module,
        "type synthetic add -w blood -l %s.NoChildren str" % module,
        "type summary add -w blood -e -x -F %s.vec_summary ^Vec_.+$" % module,
        "type synthetic add -w blood -x -l %s.VecChildren ^Vec_.+$" % module,
        # `i8` and `u8` are numbers, not characters.
        'type format add -w blood -f d char "signed char"',
        'type format add -w blood -f u "unsigned char"',
        "type category enable blood",
    ):
        debugger.HandleCommand(command)
