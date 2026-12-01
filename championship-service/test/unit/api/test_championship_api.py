import pytest

from championship_service.api.championship_api import _validate_new_data


class TestValidateNewData:

    def test_missing_name(self):
        with pytest.raises(Exception, match='name is required'):
            _validate_new_data({'robots': ['a', 'b']})

    def test_missing_robots(self):
        with pytest.raises(Exception, match='robots is required'):
            _validate_new_data({'name': 'Roborumble'})

    def test_one_robot(self):
        with pytest.raises(Exception, match='at least two robots'):
            _validate_new_data({'name': 'Roborumble', 'robots': ['a']})

    def test_valid_data_passes(self):
        _validate_new_data({'name': 'Roborumble', 'robots': ['a', 'b']})
