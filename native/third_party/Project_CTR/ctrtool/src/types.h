#pragma once
#include <tc/types.h>
#include <fmt/format.h>


namespace ctrtool {

enum ValidState : byte_t
{
	Unchecked,
	Good,
	Fail
};

}