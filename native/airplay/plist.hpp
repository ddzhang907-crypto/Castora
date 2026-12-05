#pragma once
#include <cstdint>
#include <map>
#include <stdexcept>
#include <string>
#include <vector>

namespace castora::airplay::plist {
struct Invalid : std::runtime_error {
    Invalid() : std::runtime_error("Invalid binary plist") {}
};
struct Value {
    enum Kind { Null, Boolean, Integer, Real, Text, Data, Array, Dict } kind = Null;
    uint64_t integer = 0;
    double real = 0;
    std::string bytes;
    std::vector<Value> array;
    std::map<std::string, Value> fields;
    static Value flag(bool enabled) {
        Value v;
        v.kind = Boolean;
        v.integer = enabled;
        return v;
    }
    static Value num(uint64_t n) {
        Value v;
        v.kind = Integer;
        v.integer = n;
        return v;
    }
    static Value decimal(double n) {
        Value v;
        v.kind = Real;
        v.real = n;
        return v;
    }
    static Value text(std::string s) {
        Value v;
        v.kind = Text;
        v.bytes = std::move(s);
        return v;
    }
    static Value data(std::string s) {
        Value v;
        v.kind = Data;
        v.bytes = std::move(s);
        return v;
    }
    static Value list(std::vector<Value> a) {
        Value v;
        v.kind = Array;
        v.array = std::move(a);
        return v;
    }
    static Value dict(std::map<std::string, Value> d) {
        Value v;
        v.kind = Dict;
        v.fields = std::move(d);
        return v;
    }
    const Value *get(const std::string &key) const {
        auto it = fields.find(key);
        return it == fields.end() ? nullptr : &it->second;
    }
    std::string string(const std::string &key) const {
        auto p = get(key);
        return p && p->kind == Text ? p->bytes : "";
    }
};
Value decode(const std::string &bytes);
std::string encode(const Value &root);
} // namespace castora::airplay::plist
