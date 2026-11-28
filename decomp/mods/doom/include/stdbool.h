/* doomtype.h: with __bool_true_false_are_defined, boolean = unsigned int (same size as int, as Doom needs) */
#ifndef KX_STDBOOL_H
#define KX_STDBOOL_H
#define bool int
#define true 1
#define false 0
#define __bool_true_false_are_defined 1
#endif
