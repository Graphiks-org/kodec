"""All codec tooling requires Python 3.12+ (file_digest and safe tar filters)."""
import sys

MINIMUM = (3, 12)

def require_python(version=None):
    if tuple((sys.version_info if version is None else version)[:2]) < MINIMUM:
        raise RuntimeError('Codec tools require Python 3.12 or newer')

require_python()

if __name__ == '__main__':
    print('Codec Python contract: 3.12+, current interpreter accepted')
